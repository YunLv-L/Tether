using System;
using System.Collections.ObjectModel;
using System.Linq;
using System.Windows;
using System.Windows.Media;
using TetherAgent.Models;
using TetherAgent.Services;
using WinForms = System.Windows.Forms;

namespace TetherAgent;

public partial class MainWindow : Window
{
    private readonly ObservableCollection<DeviceInfo> _devices = new();
    private readonly IdentityService _identity = new();
    private readonly ScreenStreamService _screen = new();
    private readonly CommandService _commands = new();

    private WinForms.NotifyIcon? _tray;
    private bool _exiting;

    public MainWindow()
    {
        InitializeComponent();
        DataContext = this;

        Loaded += MainWindow_Loaded;
        Closing += MainWindow_Closing;
    }

    public ObservableCollection<DeviceInfo> Devices => _devices;

    // ================================================================
    //  生命周期
    // ================================================================
    private void MainWindow_Loaded(object sender, RoutedEventArgs e)
    {
        DeviceNameText.Text = _identity.DeviceName;
        MachineCodeText.Text = _identity.MachineCode;
        IpText.Text = IdentityService.GetLocalIPv4();
        StatusText.Text = "服务运行中，等待手机连接";
        StatusBadge.Text = "运行中";

        _identity.PeersChanged += OnPeersChanged;
        _identity.Log += OnLog;
        _screen.Log += OnLog;
        _screen.IsTrusted = code => _identity.IsTrusted(code);

        _identity.Start();
        _screen.Start();

        InitTray();
        RefreshDevices();
    }

    private void MainWindow_Closing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        StopServices();
    }

    private void StopServices()
    {
        if (_exiting) return;
        _exiting = true;

        try { _identity.Stop(); } catch { }
        try { _screen.Stop(); } catch { }
        try
        {
            if (_tray != null)
            {
                _tray.Visible = false;
                _tray.Dispose();
                _tray = null;
            }
        }
        catch { }
    }

    private void ExitApplication()
    {
        StopServices();
        Application.Current.Shutdown();
    }

    // ================================================================
    //  状态刷新
    // ================================================================
    private void OnPeersChanged()
    {
        Dispatcher.BeginInvoke(new Action(RefreshDevices));
    }

    private void OnLog(string message)
    {
        Dispatcher.BeginInvoke(new Action(() =>
        {
            LogText.Text = $"{DateTime.Now:HH:mm:ss}  {message}";
        }));
    }

    private void RefreshDevices()
    {
        var latest = _identity.GetDevices();

        _devices.Clear();
        foreach (var device in latest)
        {
            _devices.Add(device);
        }

        OnlineCountText.Text = $"{_identity.OnlineCount} 台在线";
        bool online = _identity.OnlineCount > 0;
        StatusText.Text = online
            ? $"已连接 {_identity.OnlineCount} 台设备"
            : "服务运行中，等待手机连接";
        StatusText.Foreground = online
            ? (Brush)FindResource("SuccessBrush")
            : (Brush)FindResource("WarningBrush");
        EmptyStateText.Visibility = _devices.Count == 0
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    // ================================================================
    //  托盘
    // ================================================================
    private void InitTray()
    {
        try
        {
            var menu = new WinForms.ContextMenuStrip();
            menu.Items.Add("显示主界面", null, (_, _) => ShowFromTray());
            menu.Items.Add(new WinForms.ToolStripSeparator());
            menu.Items.Add("退出", null, (_, _) => ExitApplication());

            _tray = new WinForms.NotifyIcon
            {
                Icon = System.Drawing.SystemIcons.Application,
                Visible = true,
                Text = "Tether Agent",
                ContextMenuStrip = menu
            };
            _tray.DoubleClick += (_, _) => ShowFromTray();
        }
        catch
        {
            // 托盘创建失败不影响主流程
        }
    }

    private void ShowFromTray()
    {
        Show();
        WindowState = WindowState.Normal;
        Activate();
    }

    // ================================================================
    //  按钮
    // ================================================================
    private void MinimizeButton_Click(object sender, RoutedEventArgs e)
    {
        Hide();
        WindowState = WindowState.Minimized;
        OnLog("已最小化到托盘，双击托盘图标可恢复");
    }

    private void CloseButton_Click(object sender, RoutedEventArgs e) => ExitApplication();

    private void ScanButton_Click(object sender, RoutedEventArgs e)
    {
        _identity.BroadcastDiscovery();
        OnLog("已广播发现请求，等待手机响应");
    }

    private void LockButton_Click(object sender, RoutedEventArgs e)
    {
        var result = _commands.Execute("lock");
        OnLog(result.Message);
    }

    private void SleepButton_Click(object sender, RoutedEventArgs e)
    {
        var result = _commands.Execute("sleep");
        OnLog(result.Message);
    }

    private void ShutdownButton_Click(object sender, RoutedEventArgs e)
    {
        var answer = MessageBox.Show(
            "确定要关闭这台电脑吗？\n（本机操作，5 秒后执行）",
            "Tether",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);

        if (answer != MessageBoxResult.Yes) return;

        var result = _commands.Execute("shutdown");
        OnLog(result.Message);
    }
}
