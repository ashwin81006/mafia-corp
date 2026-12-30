package com.mafiacorp.server.game;

import com.mafiacorp.server.protocol.Messages.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import com.google.gson.Gson;

public class GameManager {
    private final String roomCode;
    private final ConcurrentHashMap<Integer, Player> players = new ConcurrentHashMap<>();
    private final List<Integer> joinOrder = new CopyOnWriteArrayList<>();
    private final BiConsumer<Integer, Object> sendToClient;
    private final BiConsumer<Integer, Object> broadcastToOthers;

    private static final int MIN_PLAYERS = 5;
    private static final int MAX_PLAYERS_LIMIT = 10;
    private static final int MIN_TIME_SECONDS = 15;
    private static final int MAX_TIME_SECONDS = 120;
    private static final int TIME_STEP_SECONDS = 15;

    private GameState currentState = GameState.WAITING_FOR_PLAYERS;
    private int hostId = -1;
    private int maxPlayers = 6;
    private int actionTimeSeconds = 30;
    private int discussionTimeSeconds = 45;
    private int votingTimeSeconds = 30;
    private Instant gameStartTime;

    public ConcurrentHashMap<Integer, Player> getPlayers() {
        return players;
    }

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private ScheduledFuture<?> phaseTask;

    private int roundNumber = 1;

    // Night Actions
    private Integer mafiaTargetId = null;
    private Integer doctorTargetId = null;
    private boolean detectiveActed = false;

    // Voting
    private final Map<Integer, Integer> votes = new ConcurrentHashMap<>();

    public GameManager(String roomCode, BiConsumer<Integer, Object> sendToClient, BiConsumer<Integer, Object> broadcastToOthers) {
        this.roomCode = roomCode;
        this.sendToClient = sendToClient;
        this.broadcastToOthers = broadcastToOthers;
    }

    public int getMaxPlayers() {
        return maxPlayers;
    }

    public void setInitialMaxPlayers(int requestedMax) {
        this.maxPlayers = Math.max(MIN_PLAYERS, Math.min(MAX_PLAYERS_LIMIT, requestedMax));
    }

    public void applyInitialConfig(Integer maxPlayers, Integer actionSec, Integer discussionSec, Integer votingSec) {
        if (maxPlayers != null) {
            setInitialMaxPlayers(maxPlayers);
        }
        if (actionSec != null) {
            this.actionTimeSeconds = snapTimerSeconds(actionSec);
        }
        if (discussionSec != null) {
            this.discussionTimeSeconds = snapTimerSeconds(discussionSec);
        }
        if (votingSec != null) {
            this.votingTimeSeconds = snapTimerSeconds(votingSec);
        }
    }

    private int snapTimerSeconds(int raw) {
        int clamped = Math.max(MIN_TIME_SECONDS, Math.min(MAX_TIME_SECONDS, raw));
        int stepped = Math.round((float) clamped / TIME_STEP_SECONDS) * TIME_STEP_SECONDS;
        return Math.max(MIN_TIME_SECONDS, Math.min(MAX_TIME_SECONDS, stepped));
    }

    private RoomState buildRoomState() {
        return new RoomState(
                roomCode,
                getPlayerInfos(),
                hostId,
                currentState.name(),
                maxPlayers,
                actionTimeSeconds,
                discussionTimeSeconds,
                votingTimeSeconds
        );
    }

    private boolean isMafiaSide(Player p) {
        return p != null && (p.getRole() == Role.MAFIA || p.getRole() == Role.GODFATHER);
    }

    public synchronized void handleClientMessage(int clientId, ClientMessage msg) {
        if ("JOIN_ROOM".equals(msg.type)) {
            handleJoinRoom(clientId, msg.username, msg.userId);
        } else if ("SET_MAX_PLAYERS".equals(msg.type)) {
            handleSetMaxPlayers(clientId, msg.maxPlayers);
        } else if ("SET_ROOM_CONFIG".equals(msg.type)) {
            handleSetRoomConfig(clientId, msg);
        } else if ("START_GAME".equals(msg.type)) {
            handleStartGame(clientId);
        } else if ("PUBLIC_CHAT_MESSAGE".equals(msg.type) || "CHAT_MESSAGE".equals(msg.type)) {
            handlePublicChat(clientId, msg.message);
        } else if ("MAFIA_CHAT_MESSAGE".equals(msg.type)) {
            handleMafiaChat(clientId, msg.message);
        } else if ("NIGHT_ACTION".equals(msg.type)) {
            handleNightAction(clientId, msg.targetPlayerId, msg.message); // message can distinguish Kill/Protect/Investigate
        } else if ("CAST_VOTE".equals(msg.type) || "VOTE".equals(msg.type)) {
            handleCastVote(clientId, msg.targetPlayerId);
        }
    }

    private void handleJoinRoom(int clientId, String username, String userId) {
        if (currentState != GameState.WAITING_FOR_PLAYERS) {
            // Can't join once started
            return;
        }
        if (players.size() >= maxPlayers) {
            sendMessageTo(clientId, new ErrorMessage("Room is full (" + maxPlayers + "/" + maxPlayers + " players)."));
            return;
        }
        Player newPlayer = new Player(clientId);
        newPlayer.setUsername(username);
        newPlayer.setUserId(userId);
        
        if (players.isEmpty()) {
            newPlayer.setHost(true);
            hostId = clientId;
        }
        
        players.put(clientId, newPlayer);
        if (!joinOrder.contains(clientId)) {
            joinOrder.add(clientId);
        }

        // Tell the new client the room state
        sendMessageTo(clientId, buildRoomState());

        // Broadcast to others
        broadcastToOthers.accept(clientId, new PlayerJoined(new PlayerInfo(clientId, username, true)));
    }

    private void handleSetMaxPlayers(int clientId, Integer requestedMax) {
        if (clientId != hostId || currentState != GameState.WAITING_FOR_PLAYERS || requestedMax == null) {
            return;
        }
        int clamped = Math.max(MIN_PLAYERS, Math.min(MAX_PLAYERS_LIMIT, requestedMax));
        clamped = Math.max(clamped, players.size());
        this.maxPlayers = clamped;
        broadcastAll(buildRoomState());
    }

    private void handleSetRoomConfig(int clientId, ClientMessage msg) {
        if (clientId != hostId || currentState != GameState.WAITING_FOR_PLAYERS) {
            return;
        }
        if (msg.maxPlayers != null) {
            int clamped = Math.max(MIN_PLAYERS, Math.min(MAX_PLAYERS_LIMIT, msg.maxPlayers));
            this.maxPlayers = Math.max(clamped, players.size());
        }
        if (msg.actionTimeSeconds != null) {
            this.actionTimeSeconds = snapTimerSeconds(msg.actionTimeSeconds);
        }
        if (msg.discussionTimeSeconds != null) {
            this.discussionTimeSeconds = snapTimerSeconds(msg.discussionTimeSeconds);
        }
        if (msg.votingTimeSeconds != null) {
            this.votingTimeSeconds = snapTimerSeconds(msg.votingTimeSeconds);
        }
        broadcastAll(buildRoomState());
    }

    public synchronized boolean kickPlayer(int requesterId, int targetId) {
        if (requesterId != hostId || currentState != GameState.WAITING_FOR_PLAYERS || targetId == hostId) {
            return false;
        }
        if (!players.containsKey(targetId)) {
            return false;
        }
        players.remove(targetId);
        joinOrder.remove(Integer.valueOf(targetId));
        broadcastAll(new PlayerLeft(targetId));
        broadcastAll(buildRoomState());
        return true;
    }

    public synchronized void removePlayer(int clientId) {
        players.remove(clientId);
        joinOrder.remove(Integer.valueOf(clientId));
        broadcastAll(new PlayerLeft(clientId));

        if (clientId == hostId && !joinOrder.isEmpty()) {
            // Reassign host to the second joined player (next in joinOrder)
            hostId = joinOrder.get(0);
            Player nextHost = players.get(hostId);
            if (nextHost != null) {
                nextHost.setHost(true);
            }
            broadcastAll(buildRoomState());
        } else if (!players.isEmpty()) {
            broadcastAll(buildRoomState());
        }

        if (players.isEmpty()) {
            resetMatch();
        }
    }

    private List<PlayerInfo> getPlayerInfos() {
        return players.values().stream()
                .map(p -> new PlayerInfo(
                        p.getId(),
                        p.getUsername(),
                        p.isAlive(),
                        !p.isAlive() && p.getRole() != null ? p.getRole().name() : null
                ))
                .collect(Collectors.toList());
    }

    private void handleStartGame(int clientId) {
        if (clientId != hostId || currentState != GameState.WAITING_FOR_PLAYERS) return;
        
        if (players.size() < MIN_PLAYERS || players.size() > maxPlayers) {
            System.out.println("Cannot start: Need between " + MIN_PLAYERS + " and " + maxPlayers + " players, have " + players.size());
            return;
        }

        currentState = GameState.STARTING;
        roundNumber = 1;
        gameStartTime = Instant.now();
        broadcastAll(new GameStarting());

        // Broadcast current ROOM_STATE so clients entering GamePage have full roster
        broadcastAll(buildRoomState());

        // Assign Roles:
        // 5-7 players: 1 Godfather (only Mafia-side role), 1 Doctor, 1 Detective, 1 Jester, rest Citizens
        // 8-10 players: 1 Godfather + 1 Mafia, 1 Doctor, 1 Detective, 1 Jester, rest Citizens
        List<Player> playerList = new ArrayList<>(players.values());
        Collections.shuffle(playerList);

        int total = playerList.size();
        int idx = 0;

        playerList.get(idx++).setRole(Role.GODFATHER);
        if (total >= 8) {
            playerList.get(idx++).setRole(Role.MAFIA);
        }
        playerList.get(idx++).setRole(Role.DOCTOR);
        playerList.get(idx++).setRole(Role.DETECTIVE);
        playerList.get(idx++).setRole(Role.JESTER);
        while (idx < total) {
            playerList.get(idx++).setRole(Role.CITIZEN);
        }

        List<Integer> mafiaIds = playerList.stream()
                .filter(this::isMafiaSide)
                .map(Player::getId)
                .collect(Collectors.toList());

        List<String> mafiaPartners = playerList.stream()
                .filter(this::isMafiaSide)
                .map(Player::getUsername)
                .collect(Collectors.toList());

        for (Player p : playerList) {
            if (isMafiaSide(p)) {
                sendMessageTo(p.getId(), new RoleAssigned(p.getRole().name(), mafiaIds, mafiaPartners));
            } else {
                sendMessageTo(p.getId(), new RoleAssigned(p.getRole().name(), null, null));
            }
        }

        // Give clients 9 seconds for the full-screen role reveal overlay (8s countdown) before Night 1 begins
        scheduler.schedule(this::transitionToNight, 9, TimeUnit.SECONDS);
    }

    private void transitionToNight() {
        currentState = GameState.NIGHT;
        mafiaTargetId = null;
        doctorTargetId = null;
        detectiveActed = false;

        broadcastAll(new PhaseChanged(currentState.name(), actionTimeSeconds, roundNumber));

        schedulePhaseTransition(this::resolveNight, actionTimeSeconds);
    }

    private synchronized void handleNightAction(int clientId, Integer targetId, String actionType) {
        if (currentState != GameState.NIGHT) return;
        Player p = players.get(clientId);
        if (p == null || !p.isAlive()) return;
        
        Player target = players.get(targetId);
        if (target == null || !target.isAlive()) return;

        // Mafia cannot kill themselves, Detective cannot investigate themselves; Doctor CAN self-protect
        if (clientId == targetId && p.getRole() != Role.DOCTOR) {
            System.out.println("Player " + clientId + " tried to self-target with role " + p.getRole() + ", rejected.");
            return;
        }

        // Mafia-side (Godfather / Mafia) cannot target each other
        if (isMafiaSide(p) && isMafiaSide(target)) {
            sendMessageTo(clientId, new ErrorMessage("You cannot target a fellow Mafia member."));
            return;
        }

        boolean godfatherAlive = players.values().stream().anyMatch(pl -> pl.isAlive() && pl.getRole() == Role.GODFATHER);

        if (p.getRole() == Role.GODFATHER && ("KILL".equalsIgnoreCase(actionType) || actionType == null || actionType.isEmpty())) {
            mafiaTargetId = targetId;
        } else if (p.getRole() == Role.MAFIA && ("KILL".equalsIgnoreCase(actionType) || actionType == null || actionType.isEmpty())) {
            // Godfather selects the target while alive; Mafia performs the kill.
            // If no Godfather is alive, Mafia selects directly.
            if (!godfatherAlive) {
                mafiaTargetId = targetId;
            }
        } else if (p.getRole() == Role.DOCTOR && ("PROTECT".equalsIgnoreCase(actionType) || "HEAL".equalsIgnoreCase(actionType))) {
            doctorTargetId = targetId;
        } else if (p.getRole() == Role.DETECTIVE && ("INVESTIGATE".equalsIgnoreCase(actionType) || actionType == null || actionType.isEmpty())) {
            if (!detectiveActed) {
                detectiveActed = true;
                String result = isMafiaSide(target) ? "SUSPICIOUS" : "NOT_SUSPICIOUS";
                sendMessageTo(clientId, new InvestigationResult(targetId, result));
            }
        }
    }

    private synchronized void resolveNight() {
        if (currentState != GameState.NIGHT) return;
        currentState = GameState.NIGHT_RESOLUTION;
        
        Integer victimId = null;
        String victimName = null;
        String victimRole = null;
        boolean doctorSaved = false;

        if (mafiaTargetId != null) {
            if (doctorTargetId != null && doctorTargetId.equals(mafiaTargetId)) {
                // Doctor successfully protected the target!
                doctorSaved = true;
                victimId = mafiaTargetId;
            } else {
                Player victim = players.get(mafiaTargetId);
                if (victim != null && victim.isAlive()) {
                    victim.setAlive(false);
                    victimId = mafiaTargetId;
                    victimName = victim.getUsername();
                    victimRole = victim.getRole() != null ? victim.getRole().name() : "CITIZEN";

                    // If regular Mafia is alive, Mafia performs the kill; otherwise Godfather kills directly
                    Player killer = players.values().stream()
                            .filter(p -> p.isAlive() && p.getRole() == Role.MAFIA)
                            .findFirst()
                            .orElseGet(() -> players.values().stream()
                                    .filter(p -> p.isAlive() && p.getRole() == Role.GODFATHER)
                                    .findFirst()
                                    .orElse(null));
                    if (killer != null) {
                        killer.incrementKills();
                    }
                    promoteMafiaIfGodfatherDied();
                }
            }
        }

        transitionToDay(victimId, victimName, victimRole, doctorSaved);
    }

    private void transitionToDay(Integer victimId, String victimName, String victimRole, boolean doctorSaved) {
        currentState = GameState.DAY;
        // 1. Broadcast Day PhaseChanged FIRST so dawn announcement appears before casualty report
        broadcastAll(new PhaseChanged(currentState.name(), discussionTimeSeconds, roundNumber));

        // 2. Broadcast night casualties or doctor save SECOND
        if (doctorSaved && victimId != null) {
            broadcastAll(new DoctorSaved(victimId));
        } else if (victimId != null && victimName != null) {
            broadcastAll(new PlayerDied(victimId, victimName, victimRole));
        }

        String nightWinner = getWinningFaction();
        if (nightWinner != null) {
            // Schedule endGame after 7 seconds so players can comfortably read the dawn casualties in chat
            scheduler.schedule(() -> endGame(nightWinner), 7, TimeUnit.SECONDS);
            return;
        }

        schedulePhaseTransition(this::transitionToVoting, discussionTimeSeconds);
    }

    private synchronized void transitionToVoting() {
        if (currentState != GameState.DAY) return;
        currentState = GameState.VOTING;
        votes.clear();
        broadcastAll(new VotingStarted());
        broadcastAll(new PhaseChanged(currentState.name(), votingTimeSeconds, roundNumber));
        schedulePhaseTransition(this::resolveVoting, votingTimeSeconds);
    }

    private synchronized void handleCastVote(int clientId, Integer targetId) {
        if (currentState != GameState.VOTING) return;
        Player voter = players.get(clientId);
        Player target = players.get(targetId);
        
        if (voter == null || !voter.isAlive()) return;
        if (target == null || !target.isAlive()) return;

        votes.put(clientId, targetId);
        broadcastAll(new VoteUpdate(clientId, targetId));
    }

    private synchronized void resolveVoting() {
        if (currentState != GameState.VOTING) return;
        currentState = GameState.VOTE_RESOLUTION;

        // Tally votes and track voter names for each candidate
        Map<Integer, Integer> voteCounts = new HashMap<>();
        Map<Integer, List<String>> candidateVoters = new HashMap<>();

        for (Map.Entry<Integer, Integer> voteEntry : votes.entrySet()) {
            int voterId = voteEntry.getKey();
            int targetId = voteEntry.getValue();

            voteCounts.put(targetId, voteCounts.getOrDefault(targetId, 0) + 1);

            Player voter = players.get(voterId);
            String voterName = voter != null ? voter.getUsername() : ("Player #" + voterId);
            candidateVoters.computeIfAbsent(targetId, k -> new ArrayList<>()).add(voterName);
        }

        // Find max votes
        int maxVotes = 0;
        Integer eliminatedId = null;
        boolean tie = false;

        for (Map.Entry<Integer, Integer> entry : voteCounts.entrySet()) {
            if (entry.getValue() > maxVotes) {
                maxVotes = entry.getValue();
                eliminatedId = entry.getKey();
                tie = false;
            } else if (entry.getValue() == maxVotes) {
                tie = true;
            }
        }

        // Build candidate votes list (only candidates who received votes)
        List<CandidateVote> candidateVotes = new ArrayList<>();
        for (Map.Entry<Integer, Integer> entry : voteCounts.entrySet()) {
            Player target = players.get(entry.getKey());
            if (target != null && entry.getValue() > 0) {
                List<String> votersList = candidateVoters.getOrDefault(entry.getKey(), Collections.emptyList());
                candidateVotes.add(new CandidateVote(target.getUsername(), entry.getValue(), votersList));
            }
        }
        candidateVotes.sort((a, b) -> Integer.compare(b.votes, a.votes));

        String eliminatedName = null;
        String eliminatedRole = null;
        boolean jesterWon = false;
        if (eliminatedId != null && !tie) {
            Player eliminated = players.get(eliminatedId);
            if (eliminated != null && eliminated.isAlive()) {
                eliminated.setAlive(false);
                eliminatedName = eliminated.getUsername();
                eliminatedRole = eliminated.getRole() != null ? eliminated.getRole().name() : "CITIZEN";
                if (eliminated.getRole() == Role.JESTER) {
                    jesterWon = true;
                }
            }
        } else {
            // No one eliminated on tie
            System.out.println("Voting tied or no votes, no one eliminated.");
        }

        // 1. Broadcast detailed voting results FIRST
        broadcastAll(new VotingResults(candidateVotes, eliminatedName, eliminatedRole, tie));

        // 2. Broadcast elimination verdict SECOND (if someone was eliminated)
        if (eliminatedId != null && !tie && eliminatedName != null) {
            broadcastAll(new PlayerEliminated(eliminatedId, eliminatedName, eliminatedRole));
            if ("GODFATHER".equals(eliminatedRole)) {
                promoteMafiaIfGodfatherDied();
            }
        }

        String winner = jesterWon ? "JESTER" : getWinningFaction();
        if (winner != null) {
            // Give 7 seconds so players have ample time to read the voting results and verdict in chat before Game Over triggers
            scheduler.schedule(() -> endGame(winner), 7, TimeUnit.SECONDS);
        } else {
            roundNumber++;
            // 5-second pause before next night so players have ample time to read the voting results
            scheduler.schedule(this::transitionToNight, 5, TimeUnit.SECONDS);
        }
    }

    private void promoteMafiaIfGodfatherDied() {
        boolean godfatherAlive = players.values().stream()
                .anyMatch(p -> p.isAlive() && p.getRole() == Role.GODFATHER);
        if (godfatherAlive) return;

        Player survivingMafia = players.values().stream()
                .filter(p -> p.isAlive() && p.getRole() == Role.MAFIA)
                .findFirst()
                .orElse(null);
        if (survivingMafia == null) return;

        survivingMafia.setRole(Role.GODFATHER);
        List<Integer> mafiaIds = players.values().stream()
                .filter(this::isMafiaSide)
                .map(Player::getId)
                .collect(Collectors.toList());
        List<String> mafiaPartners = players.values().stream()
                .filter(this::isMafiaSide)
                .map(Player::getUsername)
                .collect(Collectors.toList());

        sendMessageTo(survivingMafia.getId(), new RoleAssigned(Role.GODFATHER.name(), mafiaIds, mafiaPartners));
        System.out.println("Godfather died! Promoted Mafia " + survivingMafia.getUsername() + " to GODFATHER.");
    }

    private String getWinningFaction() {
        long aliveMafia = players.values().stream().filter(p -> p.isAlive() && isMafiaSide(p)).count();
        long aliveNonMafia = players.values().stream().filter(p -> p.isAlive() && !isMafiaSide(p)).count();

        if (aliveMafia == 0) {
            return "CITIZENS";
        } else if (aliveMafia >= aliveNonMafia) {
            return "MAFIA";
        }
        return null;
    }

    private void endGame(String winner) {
        currentState = GameState.GAME_OVER;
        broadcastAll(new GameOver(winner));
        
        sendMatchResult(winner);
        
        if (phaseTask != null) {
            phaseTask.cancel(false);
        }
        
        // Reset match after some time so players can review results and play again
        scheduler.schedule(this::resetMatch, 60, TimeUnit.SECONDS);
    }

    private void sendMatchResult(String winner) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("winningFaction", winner);
            payload.put("startedAt", gameStartTime != null ? gameStartTime.toString() : Instant.now().toString());
            payload.put("endedAt", Instant.now().toString());

            List<Map<String, Object>> playersData = new ArrayList<>();
            for (Player p : players.values()) {
                if (p.getUserId() == null || p.getUserId().isEmpty()) continue; // Skip guests
                
                Map<String, Object> pData = new HashMap<>();
                pData.put("userId", p.getUserId());
                pData.put("role", p.getRole().name());
                boolean won = (winner.equals("MAFIA") && isMafiaSide(p))
                        || (winner.equals("CITIZENS") && !isMafiaSide(p) && p.getRole() != Role.JESTER)
                        || (winner.equals("JESTER") && p.getRole() == Role.JESTER);
                pData.put("won", won);
                pData.put("survived", p.isAlive());
                pData.put("kills", p.getKills());
                pData.put("votesReceived", 0);
                playersData.add(pData);
            }
            payload.put("players", playersData);

            String json = new Gson().toJson(payload);
            System.out.println("Sending Match Result: " + json);

            String apiBase = System.getenv().getOrDefault("API_URL", "http://localhost:5130");
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiBase + "/api/internal/matches"))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Secret", "SuperSecretKeyForInternalJavaServer123!")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenAccept(res -> System.out.println("API Response: " + res.statusCode()));
        } catch (Exception e) {
            System.err.println("Failed to send match results: " + e.getMessage());
        }
    }

    private synchronized void resetMatch() {
        currentState = GameState.WAITING_FOR_PLAYERS;
        roundNumber = 1;
        for (Player p : players.values()) {
            p.setRole(Role.UNASSIGNED);
            p.setAlive(true);
        }
        if (phaseTask != null) {
            phaseTask.cancel(false);
        }
        
        broadcastAll(buildRoomState());
    }

    private void handlePublicChat(int clientId, String message) {
        if (currentState != GameState.DAY && currentState != GameState.VOTING && currentState != GameState.WAITING_FOR_PLAYERS) return;
        Player p = players.get(clientId);
        if (p == null || (!p.isAlive() && currentState != GameState.WAITING_FOR_PLAYERS)) return;

        broadcastAll(new ChatMessage("PUBLIC_CHAT_MESSAGE", clientId, message));
    }

    private void handleMafiaChat(int clientId, String message) {
        if (currentState != GameState.NIGHT) return;
        Player p = players.get(clientId);
        if (p == null || !p.isAlive() || !isMafiaSide(p)) return;

        ChatMessage chatMsg = new ChatMessage("MAFIA_CHAT_MESSAGE", clientId, message);
        for (Player other : players.values()) {
            if (other.isAlive() && isMafiaSide(other)) {
                sendMessageTo(other.getId(), chatMsg);
            }
        }
    }

    private void schedulePhaseTransition(Runnable task, int delaySeconds) {
        if (phaseTask != null) {
            phaseTask.cancel(false);
        }
        phaseTask = scheduler.schedule(() -> {
            try {
                task.run();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    public void sendMessageTo(int clientId, Object msg) {
        sendToClient.accept(clientId, msg);
    }
    
    public void broadcastAll(Object msg) {
        broadcastToOthers.accept(-1, msg);
    }
}
