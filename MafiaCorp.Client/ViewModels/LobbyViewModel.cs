using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MafiaCorp.Client.Services;
using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;

namespace MafiaCorp.Client.ViewModels;

public class LobbyPlayerItem
{
    public int Id { get; set; }
    public string Username { get; set; } = string.Empty;
    public string Initial => !string.IsNullOrEmpty(Username) ? Username[..1].ToUpper() : "?";
    public bool IsHost { get; set; }
    public bool IsLocalUser { get; set; }
    public bool CanKick { get; set; }
}

[QueryProperty(nameof(RoomCode), "RoomCode")]
[QueryProperty(nameof(Username), "Username")]
[QueryProperty(nameof(UserId), "UserId")]
public partial class LobbyViewModel : ObservableObject, IDisposable
{
    private readonly GameClientService _gameClient;

    [ObservableProperty]
    private string roomCode = string.Empty;

    [ObservableProperty]
    private string username = string.Empty;

    [ObservableProperty]
    private string userId = string.Empty;

    [ObservableProperty]
    private bool isHost;

    [ObservableProperty]
    private int maxPlayers = 6;

    [ObservableProperty]
    private int actionTimeSeconds = 30;

    [ObservableProperty]
    private int discussionTimeSeconds = 45;

    [ObservableProperty]
    private int votingTimeSeconds = 30;

    [ObservableProperty]
    private string memberCountText = "0 / 6 Players";

    [ObservableProperty]
    private string startStatusText = "Waiting for players to join...";

    [ObservableProperty]
    private bool canStart = false;

    [ObservableProperty]
    private string copyStatus = "Tap room code to copy";

    public ObservableCollection<string> Players { get; } = new();
    public ObservableCollection<LobbyPlayerItem> LobbyPlayers { get; } = new();

    public LobbyViewModel(GameClientService gameClient)
    {
        _gameClient = gameClient;
    }

    public void Initialize()
    {
        _gameClient.OnMessageReceived -= OnMessageReceived;
        _gameClient.OnMessageReceived += OnMessageReceived;

        if (_gameClient.LastRoomStateJson != null)
        {
            OnMessageReceived(_gameClient.LastRoomStateJson);
        }
    }

    private void UpdateStatus()
    {
        MemberCountText = $"{LobbyPlayers.Count} / {MaxPlayers} Players";
        if (LobbyPlayers.Count < 5)
        {
            StartStatusText = $"Need {5 - LobbyPlayers.Count} more player(s) to start (min 5, max {MaxPlayers})";
            CanStart = false;
        }
        else if (LobbyPlayers.Count > MaxPlayers)
        {
            StartStatusText = $"Too many players ({LobbyPlayers.Count}/{MaxPlayers}).";
            CanStart = false;
        }
        else
        {
            StartStatusText = IsHost
                ? $"Ready to start! ({LobbyPlayers.Count}/{MaxPlayers} players)"
                : $"Ready ({LobbyPlayers.Count}/{MaxPlayers}) — Waiting for Host to start.";
            CanStart = IsHost;
        }
    }

    private void RefreshKickPermissions()
    {
        var updated = LobbyPlayers.Select(p => new LobbyPlayerItem
        {
            Id = p.Id,
            Username = p.Username,
            IsHost = p.IsHost,
            IsLocalUser = p.IsLocalUser,
            CanKick = IsHost && !p.IsHost && !p.IsLocalUser
        }).ToList();

        LobbyPlayers.Clear();
        foreach (var item in updated)
        {
            LobbyPlayers.Add(item);
        }
    }

    private void OnMessageReceived(string json)
    {
        MainThread.BeginInvokeOnMainThread(async () =>
        {
            try
            {
                using var doc = JsonDocument.Parse(json);
                var type = doc.RootElement.GetProperty("type").GetString();

                if (type == "ROOM_STATE")
                {
                    if (doc.RootElement.TryGetProperty("roomCode", out var rcProp) && !string.IsNullOrWhiteSpace(rcProp.GetString()))
                    {
                        RoomCode = rcProp.GetString()!;
                    }

                    if (doc.RootElement.TryGetProperty("maxPlayers", out var maxProp))
                    {
                        MaxPlayers = Math.Clamp(maxProp.GetInt32(), 5, 10);
                    }
                    if (doc.RootElement.TryGetProperty("actionTimeSeconds", out var actProp))
                    {
                        ActionTimeSeconds = Math.Clamp(actProp.GetInt32(), 15, 120);
                    }
                    if (doc.RootElement.TryGetProperty("discussionTimeSeconds", out var discProp))
                    {
                        DiscussionTimeSeconds = Math.Clamp(discProp.GetInt32(), 15, 120);
                    }
                    if (doc.RootElement.TryGetProperty("votingTimeSeconds", out var voteProp))
                    {
                        VotingTimeSeconds = Math.Clamp(voteProp.GetInt32(), 15, 120);
                    }

                    int hostId = doc.RootElement.TryGetProperty("hostId", out var hostElement)
                        ? hostElement.GetInt32()
                        : -1;

                    var parsedPlayers = new List<(int id, string name, bool isThisHost, bool isMe)>();
                    bool localIsHost = false;

                    foreach (var p in doc.RootElement.GetProperty("players").EnumerateArray())
                    {
                        var pName = p.GetProperty("username").GetString() ?? "Unknown";
                        var pId = p.GetProperty("id").GetInt32();
                        var isThisHost = (pId == hostId);
                        var isMe = !string.IsNullOrEmpty(Username) && pName.Equals(Username, StringComparison.OrdinalIgnoreCase);
                        if (isMe) localIsHost = isThisHost;
                        parsedPlayers.Add((pId, pName, isThisHost, isMe));
                    }

                    IsHost = localIsHost;

                    Players.Clear();
                    LobbyPlayers.Clear();
                    foreach (var item in parsedPlayers)
                    {
                        Players.Add(item.name);
                        LobbyPlayers.Add(new LobbyPlayerItem
                        {
                            Id = item.id,
                            Username = item.name,
                            IsHost = item.isThisHost,
                            IsLocalUser = item.isMe,
                            CanKick = localIsHost && !item.isThisHost && !item.isMe
                        });
                    }

                    UpdateStatus();
                }
                else if (type == "PLAYER_JOINED")
                {
                    var pObj = doc.RootElement.GetProperty("player");
                    var pId = pObj.GetProperty("id").GetInt32();
                    var pName = pObj.GetProperty("username").GetString() ?? "Unknown";
                    if (!LobbyPlayers.Any(x => x.Id == pId))
                    {
                        var isMe = !string.IsNullOrEmpty(Username) && pName.Equals(Username, StringComparison.OrdinalIgnoreCase);
                        Players.Add(pName);
                        LobbyPlayers.Add(new LobbyPlayerItem
                        {
                            Id = pId,
                            Username = pName,
                            IsHost = false,
                            IsLocalUser = isMe,
                            CanKick = IsHost && !isMe
                        });
                    }
                    UpdateStatus();
                }
                else if (type == "PLAYER_LEFT")
                {
                    if (doc.RootElement.TryGetProperty("id", out var idProp))
                    {
                        var leftId = idProp.GetInt32();
                        var existing = LobbyPlayers.FirstOrDefault(x => x.Id == leftId);
                        if (existing != null)
                        {
                            LobbyPlayers.Remove(existing);
                            Players.Remove(existing.Username);
                        }
                    }
                    UpdateStatus();
                }
                else if (type == "KICKED")
                {
                    _gameClient.OnMessageReceived -= OnMessageReceived;
                    _gameClient.Disconnect();
                    await Shell.Current.GoToAsync("..");
                }
                else if (type == "ERROR")
                {
                    if (doc.RootElement.TryGetProperty("message", out var errProp))
                    {
                        StartStatusText = errProp.GetString() ?? "Error occurred.";
                    }
                }
                else if (type == "ROLE_ASSIGNED")
                {
                    var role = doc.RootElement.GetProperty("role").GetString();
                    _gameClient.OnMessageReceived -= OnMessageReceived;
                    await Shell.Current.GoToAsync($"{nameof(Views.GamePage)}?Role={role}&Username={Username}&UserId={UserId}");
                }
            }
            catch { }
        });
    }

    private async Task SendLobbyTimersAsync(int action, int discuss, int voting)
    {
        if (!IsHost) return;
        await _gameClient.SendMessageAsync(new
        {
            type = "SET_ROOM_CONFIG",
            actionTimeSeconds = action,
            discussionTimeSeconds = discuss,
            votingTimeSeconds = voting
        });
    }

    [RelayCommand]
    private Task DecreaseActionTimeAsync() =>
        ActionTimeSeconds > 15 ? SendLobbyTimersAsync(ActionTimeSeconds - 15, DiscussionTimeSeconds, VotingTimeSeconds) : Task.CompletedTask;

    [RelayCommand]
    private Task IncreaseActionTimeAsync() =>
        ActionTimeSeconds < 120 ? SendLobbyTimersAsync(ActionTimeSeconds + 15, DiscussionTimeSeconds, VotingTimeSeconds) : Task.CompletedTask;

    [RelayCommand]
    private Task DecreaseDiscussionTimeAsync() =>
        DiscussionTimeSeconds > 15 ? SendLobbyTimersAsync(ActionTimeSeconds, DiscussionTimeSeconds - 15, VotingTimeSeconds) : Task.CompletedTask;

    [RelayCommand]
    private Task IncreaseDiscussionTimeAsync() =>
        DiscussionTimeSeconds < 120 ? SendLobbyTimersAsync(ActionTimeSeconds, DiscussionTimeSeconds + 15, VotingTimeSeconds) : Task.CompletedTask;

    [RelayCommand]
    private Task DecreaseVotingTimeAsync() =>
        VotingTimeSeconds > 15 ? SendLobbyTimersAsync(ActionTimeSeconds, DiscussionTimeSeconds, VotingTimeSeconds - 15) : Task.CompletedTask;

    [RelayCommand]
    private Task IncreaseVotingTimeAsync() =>
        VotingTimeSeconds < 120 ? SendLobbyTimersAsync(ActionTimeSeconds, DiscussionTimeSeconds, VotingTimeSeconds + 15) : Task.CompletedTask;

    [RelayCommand]
    private async Task KickPlayerAsync(int playerId)
    {
        if (!IsHost || playerId <= 0) return;
        await _gameClient.SendMessageAsync(new { type = "KICK_PLAYER", targetPlayerId = playerId });
    }

    [RelayCommand]
    private async Task CopyCodeAsync()
    {
        if (string.IsNullOrWhiteSpace(RoomCode)) return;
        await Clipboard.Default.SetTextAsync(RoomCode);
        CopyStatus = "✓ Room Code copied to clipboard!";
        await Task.Delay(2000);
        CopyStatus = "Tap room code to copy";
    }

    [RelayCommand]
    private async Task StartGameAsync()
    {
        await _gameClient.SendMessageAsync(new { type = "START_GAME" });
    }

    [RelayCommand]
    private async Task LeaveLobbyAsync()
    {
        _gameClient.OnMessageReceived -= OnMessageReceived;
        _gameClient.Disconnect();
        await Shell.Current.GoToAsync("..");
    }

    public void Dispose()
    {
        _gameClient.OnMessageReceived -= OnMessageReceived;
    }
}
