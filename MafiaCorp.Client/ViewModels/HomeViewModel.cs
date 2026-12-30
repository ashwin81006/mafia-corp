using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MafiaCorp.Client.Models;
using MafiaCorp.Client.Services;
using System.Text.Json;
using System.Threading.Tasks;

namespace MafiaCorp.Client.ViewModels;

public partial class HomeViewModel : ObservableObject
{
    private readonly ApiService _apiService;
    private readonly GameClientService _gameClient;

    [ObservableProperty]
    private PlayerStats? stats;

    [ObservableProperty]
    private string username = string.Empty;
    
    [ObservableProperty]
    private int userId;

    [ObservableProperty]
    private string roomCodeToJoin = string.Empty;

    [ObservableProperty]
    private int selectedMaxPlayers = 6;

    [ObservableProperty]
    private int actionTimeSeconds = 30;

    [ObservableProperty]
    private int discussionTimeSeconds = 45;

    [ObservableProperty]
    private int votingTimeSeconds = 30;

    [ObservableProperty]
    private bool isHelpVisible;

    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(HasJoinError))]
    private string joinErrorMessage = string.Empty;

    public bool HasJoinError => !string.IsNullOrEmpty(JoinErrorMessage);

    public string UserInitial => !string.IsNullOrEmpty(Username) ? Username[..1].ToUpper() : "M";

    public string WinRateText
    {
        get
        {
            if (Stats == null || Stats.GamesPlayed == 0) return "0%";
            var rate = (double)Stats.GamesWon / Stats.GamesPlayed * 100.0;
            return $"{rate:0}%";
        }
    }

    partial void OnUsernameChanged(string value)
    {
        OnPropertyChanged(nameof(UserInitial));
    }

    partial void OnStatsChanged(PlayerStats? value)
    {
        OnPropertyChanged(nameof(WinRateText));
    }

    private bool _isJoiningRoom;

    public HomeViewModel(ApiService apiService, GameClientService gameClient)
    {
        _apiService = apiService;
        _gameClient = gameClient;
    }

    public void OnAppearing()
    {
        _gameClient.OnMessageReceived -= OnMessageReceived;
        _gameClient.OnMessageReceived += OnMessageReceived;
        _isJoiningRoom = false;
    }

    public void OnDisappearing()
    {
        _gameClient.OnMessageReceived -= OnMessageReceived;
        _isJoiningRoom = false;
    }

    public async Task InitializeAsync()
    {
        var me = await _apiService.GetMeAsync();
        if (me != null)
        {
            Username = me.Username;
            UserId = me.Id;
        }

        Stats = await _apiService.GetMyStatsAsync();
    }

    private void OnMessageReceived(string json)
    {
        using var doc = JsonDocument.Parse(json);
        var type = doc.RootElement.GetProperty("type").GetString();

        if (type == "ROOM_CREATED")
        {
            var code = doc.RootElement.GetProperty("roomCode").GetString();
            _isJoiningRoom = false;
            
            // The creator must explicitly join the room they just created
            Task.Run(async () => {
                await _gameClient.SendMessageAsync(new { 
                    type = "JOIN_ROOM", 
                    roomCode = code,
                    username = Username,
                    userId = UserId.ToString()
                });
            });

            MainThread.BeginInvokeOnMainThread(async () =>
            {
                await Shell.Current.GoToAsync($"{nameof(Views.LobbyPage)}?RoomCode={code}&Username={Username}&UserId={UserId}");
            });
        }
        else if (type == "ROOM_STATE")
        {
            if (_isJoiningRoom)
            {
                _isJoiningRoom = false;
                var code = RoomCodeToJoin.Trim().ToUpper();
                if (doc.RootElement.TryGetProperty("roomCode", out var rcProp) && !string.IsNullOrWhiteSpace(rcProp.GetString()))
                {
                    code = rcProp.GetString()!;
                }
                MainThread.BeginInvokeOnMainThread(async () =>
                {
                    JoinErrorMessage = string.Empty;
                    await Shell.Current.GoToAsync($"{nameof(Views.LobbyPage)}?RoomCode={code}&Username={Username}&UserId={UserId}");
                });
            }
        }
        else if (type == "ERROR")
        {
            if (doc.RootElement.TryGetProperty("message", out var errProp))
            {
                var err = errProp.GetString() ?? "Could not join room.";
                _isJoiningRoom = false;
                MainThread.BeginInvokeOnMainThread(() =>
                {
                    JoinErrorMessage = err;
                });
            }
        }
    }

    [RelayCommand]
    private void DecreaseSelectedMaxPlayers()
    {
        if (SelectedMaxPlayers > 5)
            SelectedMaxPlayers--;
    }

    [RelayCommand]
    private void IncreaseSelectedMaxPlayers()
    {
        if (SelectedMaxPlayers < 10)
            SelectedMaxPlayers++;
    }

    [RelayCommand]
    private void DecreaseActionTime()
    {
        if (ActionTimeSeconds > 15) ActionTimeSeconds -= 15;
    }

    [RelayCommand]
    private void IncreaseActionTime()
    {
        if (ActionTimeSeconds < 120) ActionTimeSeconds += 15;
    }

    [RelayCommand]
    private void DecreaseDiscussionTime()
    {
        if (DiscussionTimeSeconds > 15) DiscussionTimeSeconds -= 15;
    }

    [RelayCommand]
    private void IncreaseDiscussionTime()
    {
        if (DiscussionTimeSeconds < 120) DiscussionTimeSeconds += 15;
    }

    [RelayCommand]
    private void DecreaseVotingTime()
    {
        if (VotingTimeSeconds > 15) VotingTimeSeconds -= 15;
    }

    [RelayCommand]
    private void IncreaseVotingTime()
    {
        if (VotingTimeSeconds < 120) VotingTimeSeconds += 15;
    }

    [RelayCommand]
    private async Task CreateRoomAsync()
    {
        _isJoiningRoom = false;
        if (await _gameClient.ConnectAsync())
        {
            await _gameClient.SendMessageAsync(new
            {
                type = "CREATE_ROOM",
                maxPlayers = SelectedMaxPlayers,
                actionTimeSeconds = ActionTimeSeconds,
                discussionTimeSeconds = DiscussionTimeSeconds,
                votingTimeSeconds = VotingTimeSeconds
            });
        }
    }

    [RelayCommand]
    private async Task JoinRoomAsync()
    {
        if (string.IsNullOrWhiteSpace(RoomCodeToJoin)) return;

        JoinErrorMessage = string.Empty;
        _isJoiningRoom = true;
        if (await _gameClient.ConnectAsync())
        {
            await _gameClient.SendMessageAsync(new { 
                type = "JOIN_ROOM", 
                roomCode = RoomCodeToJoin.Trim().ToUpper(),
                username = Username,
                userId = UserId.ToString()
            });
        }
        else
        {
            _isJoiningRoom = false;
        }
    }

    [RelayCommand]
    private void OpenHelp()
    {
        IsHelpVisible = true;
    }

    [RelayCommand]
    private void CloseHelp()
    {
        IsHelpVisible = false;
    }

    [RelayCommand]
    private async Task QuitAsync()
    {
        _apiService.Logout();
        await Shell.Current.GoToAsync("//LoginPage");
    }
}
