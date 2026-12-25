using Microsoft.Win32;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using IOPath = System.IO.Path;

namespace DuckSend
{
    public sealed class MainWindow : Window
    {
        // Minimalist color palette (matching Android Theme.kt)
        private static readonly Brush BgBrush = BrushFromHex("#FAFAFC");
        private static readonly Brush SurfaceBrush = BrushFromHex("#FFFFFF");
        private static readonly Brush SurfaceVarBrush = BrushFromHex("#F2F2F6");
        private static readonly Brush HairlineBrush = BrushFromHex("#EAEAEF");
        private static readonly Brush InkBrush = BrushFromHex("#111113");
        private static readonly Brush MutedBrush = BrushFromHex("#71717A");
        private static readonly Brush AccentBrush = BrushFromHex("#007AFF");
        private static readonly Brush SuccessBrush = BrushFromHex("#24A148");
        private static readonly Brush SuccessSoftBrush = BrushFromHex("#E8F7ED");
        private static readonly Brush DangerBrush = BrushFromHex("#D93025");

        private string _deviceId;
        private string _deviceAlias;
        private NearbyDiscoveryManager _discovery;

        // UI state
        private int _selectedTab = 0; // 0 = Send, 1 = Receive
        private List<NearbyPeer> _nearbyPeers = new List<NearbyPeer>();
        private string _invitingPeerId = null;
        private string _inviteFeedback = null;
        private int _inviteFeedbackSeq = 0;

        // Send state
        private enum SendPhase { Idle, Ready, Sending, Completed, Error }
        private SendPhase _sendPhase = SendPhase.Idle;
        private List<SelectedFile> _selectedFiles = new List<SelectedFile>();
        private ConnectionPayload _sendPayload;
        private TransferProgress _sendProgress;
        private string _sendError = "";
        private int _completedSentCount;
        private FileTransferServer _activeServer;
        private string _activeSendToken;
        private readonly List<NearbyPeer> _invitedPeers = new List<NearbyPeer>();
        private long _lastSendProgressTicks;
        private long _readyIdleSinceTicks;
        private DispatcherTimer _watchdogTimer;

        // Manual IP connect UI state (preserved across renders)
        private bool _showManualConnect = false;
        private string _manualAddrText = "";
        private string _manualCodeText = "";
        private string _manualErrorText = "";

        // Receive state
        private enum ReceivePhase { Waiting, Connecting, Confirming, Downloading, Completed, Error }
        private ReceivePhase _receivePhase = ReceivePhase.Waiting;
        private ConnectionPayload _pendingPayload;
        private TransferManifest _pendingManifest;
        private TransferProgress _receiveProgress;
        private List<string> _receivedFiles = new List<string>();
        private string _receiveMessage = "";
        private CancellationTokenSource _receiveCts;

        // Root dynamic containers
        private TextBlock _aliasPillText;
        private Border _tabSendBtn;
        private TextBlock _tabSendLabel;
        private Border _tabRecvBtn;
        private TextBlock _tabRecvLabel;
        private ContentControl _bodyHost;

        public MainWindow(string[] startupArgs)
        {
            DeviceAlias.LoadOrCreate(out _deviceId, out _deviceAlias);

            Title = "DuckSend";
            Width = 440;
            Height = 560;
            MinWidth = 390;
            MinHeight = 500;
            WindowStartupLocation = WindowStartupLocation.CenterScreen;
            Background = BgBrush;
            FontFamily = new FontFamily("Segoe UI");
            AllowDrop = true;

            TryLoadWindowIcon();
            BuildShell();

            DragOver += OnWindowDragOver;
            Drop += OnWindowDrop;
            Closed += OnWindowClosed;

            // Watchdog:
            // 1. If receiver vanishes mid-upload for >12s, revert Sending -> Ready.
            // 2. If Ready sits idle for 5 minutes, auto-expire to close server cleanly.
            _watchdogTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
            _watchdogTimer.Tick += (s, e) =>
            {
                int now = Environment.TickCount;
                if (_sendPhase == SendPhase.Sending &&
                    unchecked(now - (int)_lastSendProgressTicks) > 12_000)
                {
                    RevertSendingToReady();
                }
                else if (_sendPhase == SendPhase.Ready &&
                    unchecked(now - (int)_readyIdleSinceTicks) > 300_000)
                {
                    StopSendingSession();
                    _sendPhase = SendPhase.Error;
                    _sendError = "Session expired after 5 minutes of inactivity.";
                    RenderActiveTab();
                }
            };
            _watchdogTimer.Start();

            StartDiscovery();
            RenderActiveTab();

            // Support launching with file paths (e.g. dropping files onto Desktop shortcut)
            if (startupArgs != null && startupArgs.Length > 0)
            {
                var files = ExpandDroppedPaths(startupArgs);
                if (files.Count > 0)
                {
                    Dispatcher.BeginInvoke(new Action(() => SelectFilesAndStart(files)));
                }
            }
        }

        private void TryLoadWindowIcon()
        {
            try
            {
                string exePath = Process.GetCurrentProcess().MainModule.FileName;
                using (var ico = System.Drawing.Icon.ExtractAssociatedIcon(exePath))
                {
                    if (ico != null)
                    {
                        using (var bmp = ico.ToBitmap())
                        using (var ms = new MemoryStream())
                        {
                            bmp.Save(ms, System.Drawing.Imaging.ImageFormat.Png);
                            ms.Position = 0;
                            var bi = new BitmapImage();
                            bi.BeginInit();
                            bi.CacheOption = BitmapCacheOption.OnLoad;
                            bi.StreamSource = ms;
                            bi.EndInit();
                            bi.Freeze();
                            Icon = bi;
                        }
                    }
                }
            }
            catch { }
        }

        private void BuildShell()
        {
            var root = new Grid { Margin = new Thickness(24, 18, 24, 22) };
            root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            // 1. Header: Duck logo + "DuckSend" + clickable alias pill
            var header = new Grid { Margin = new Thickness(0, 0, 0, 18) };
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var brandRow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            brandRow.Children.Add(BuildMiniDuckBadge(28));
            brandRow.Children.Add(new TextBlock
            {
                Text = "DuckSend",
                FontSize = 20,
                FontWeight = FontWeights.SemiBold,
                Foreground = InkBrush,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(10, 0, 0, 0)
            });
            Grid.SetColumn(brandRow, 0);
            header.Children.Add(brandRow);

            _aliasPillText = new TextBlock
            {
                Text = _deviceAlias,
                FontSize = 12.5,
                FontWeight = FontWeights.Medium,
                Foreground = InkBrush
            };
            var aliasPill = new Border
            {
                Background = SurfaceBrush,
                BorderBrush = HairlineBrush,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(16),
                Padding = new Thickness(12, 6, 12, 6),
                Cursor = Cursors.Hand,
                ToolTip = "Click to randomize your device name",
                Child = _aliasPillText
            };
            aliasPill.MouseLeftButtonUp += (s, e) =>
            {
                _deviceAlias = DeviceAlias.Randomize(_deviceId, _deviceAlias);
                _aliasPillText.Text = _deviceAlias;
                if (_selectedTab == 1 && _receivePhase == ReceivePhase.Waiting) RenderActiveTab();
            };
            Grid.SetColumn(aliasPill, 1);
            header.Children.Add(aliasPill);

            Grid.SetRow(header, 0);
            root.Children.Add(header);

            // 2. Minimalist Segmented Pill (Send | Receive)
            var pillOuter = new Border
            {
                Background = SurfaceVarBrush,
                CornerRadius = new CornerRadius(13),
                Padding = new Thickness(4),
                Height = 44,
                Margin = new Thickness(0, 0, 0, 20)
            };
            var pillGrid = new Grid();
            pillGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            pillGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            _tabSendLabel = new TextBlock { Text = "Send", FontSize = 13.5, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
            _tabSendBtn = new Border { CornerRadius = new CornerRadius(10), Cursor = Cursors.Hand, Child = _tabSendLabel };
            _tabSendBtn.MouseLeftButtonUp += (s, e) => SwitchTab(0);
            Grid.SetColumn(_tabSendBtn, 0);
            pillGrid.Children.Add(_tabSendBtn);

            _tabRecvLabel = new TextBlock { Text = "Receive", FontSize = 13.5, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
            _tabRecvBtn = new Border { CornerRadius = new CornerRadius(10), Cursor = Cursors.Hand, Child = _tabRecvLabel };
            _tabRecvBtn.MouseLeftButtonUp += (s, e) => SwitchTab(1);
            Grid.SetColumn(_tabRecvBtn, 1);
            pillGrid.Children.Add(_tabRecvBtn);

            pillOuter.Child = pillGrid;
            Grid.SetRow(pillOuter, 1);
            root.Children.Add(pillOuter);

            // 3. Body content host
            var scroller = new ScrollViewer
            {
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
                BorderThickness = new Thickness(0)
            };
            _bodyHost = new ContentControl();
            scroller.Content = _bodyHost;
            Grid.SetRow(scroller, 2);
            root.Children.Add(scroller);

            Content = root;
            UpdateTabVisuals();
        }

        private static UIElement BuildMiniDuckBadge(double size)
        {
            var badge = new Border
            {
                Width = size,
                Height = size,
                CornerRadius = new CornerRadius(size * 0.28),
                Background = InkBrush
            };
            var canvas = new Canvas { Width = 108, Height = 108 };
            canvas.Children.Add(new System.Windows.Shapes.Path
            {
                Fill = BrushFromHex("#FFB703"),
                Data = Geometry.Parse("M67.5,37.5 L77.5,39.5 Q80.5,40.2 80.5,41.6 Q80.5,43.0 77.5,43.4 L67.5,44.0 Z")
            });
            canvas.Children.Add(new System.Windows.Shapes.Path
            {
                Fill = Brushes.White,
                Data = Geometry.Parse("M50,45 C46,51 39,52 31,47 C29,62 39,73 55,73 C68,73 74,65 73,57 C72,51 68,48 65,47 Z")
            });
            var head = new Ellipse { Width = 22, Height = 22, Fill = Brushes.White };
            Canvas.SetLeft(head, 48);
            Canvas.SetTop(head, 30);
            canvas.Children.Add(head);
            var eye = new Ellipse { Width = 4.2, Height = 4.2, Fill = InkBrush };
            Canvas.SetLeft(eye, 60.4);
            Canvas.SetTop(eye, 37.4);
            canvas.Children.Add(eye);

            badge.Child = new Viewbox { Child = canvas };
            return badge;
        }

        private void SwitchTab(int tab)
        {
            if (_selectedTab == tab) return;
            _selectedTab = tab;
            UpdateTabVisuals();
            RenderActiveTab();
        }

        private void UpdateTabVisuals()
        {
            bool sendActive = _selectedTab == 0;
            _tabSendBtn.Background = sendActive ? SurfaceBrush : Brushes.Transparent;
            _tabSendLabel.Foreground = sendActive ? InkBrush : MutedBrush;
            _tabSendLabel.FontWeight = sendActive ? FontWeights.SemiBold : FontWeights.Medium;

            _tabRecvBtn.Background = !sendActive ? SurfaceBrush : Brushes.Transparent;
            _tabRecvLabel.Foreground = !sendActive ? InkBrush : MutedBrush;
            _tabRecvLabel.FontWeight = !sendActive ? FontWeights.SemiBold : FontWeights.Medium;
        }

        private void StartDiscovery()
        {
            _discovery = new NearbyDiscoveryManager(
                deviceId: _deviceId,
                aliasProvider: () => _deviceAlias,
                onInviteReceived: (payload, inlineManifest) =>
                {
                    Dispatcher.BeginInvoke(new Action(() => OnIncomingInvite(payload, inlineManifest)));
                },
                onCancelReceived: cancelledToken =>
                {
                    Dispatcher.BeginInvoke(new Action(() =>
                    {
                        if (_pendingPayload != null &&
                            _pendingPayload.Token == cancelledToken &&
                            (_receivePhase == ReceivePhase.Confirming || _receivePhase == ReceivePhase.Connecting))
                        {
                            DeclineOrResetReceive();
                        }
                    }));
                },
                onPeersUpdated: peers =>
                {
                    Dispatcher.BeginInvoke(new Action(() =>
                    {
                        bool changed = !PeersEqual(_nearbyPeers, peers);
                        _nearbyPeers = peers;
                        if (changed && _selectedTab == 0 && (_sendPhase == SendPhase.Idle || _sendPhase == SendPhase.Ready))
                        {
                            RenderActiveTab();
                        }
                    }));
                });
            _discovery.Start();
        }

        private static bool PeersEqual(List<NearbyPeer> a, List<NearbyPeer> b)
        {
            if (a.Count != b.Count) return false;
            for (int i = 0; i < a.Count; i++)
            {
                if (a[i].Id != b[i].Id || a[i].Alias != b[i].Alias || a[i].Ip != b[i].Ip || a[i].InvitePort != b[i].InvitePort)
                    return false;
            }
            return true;
        }

        // -------------------- DRAG & DROP / FILE PICKER --------------------

        private void OnWindowDragOver(object sender, DragEventArgs e)
        {
            e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
            e.Handled = true;
        }

        private void OnWindowDrop(object sender, DragEventArgs e)
        {
            if (!e.Data.GetDataPresent(DataFormats.FileDrop)) return;
            var rawPaths = e.Data.GetData(DataFormats.FileDrop) as string[];
            var files = ExpandDroppedPaths(rawPaths);
            if (files.Count > 0)
            {
                _selectedTab = 0;
                UpdateTabVisuals();
                SelectFilesAndStart(files);
            }
        }

        private void OpenFilePicker()
        {
            var dlg = new OpenFileDialog
            {
                Title = "Select files to send",
                Multiselect = true,
                Filter = "All files (*.*)|*.*"
            };
            if (dlg.ShowDialog(this) == true && dlg.FileNames.Length > 0)
            {
                SelectFilesAndStart(dlg.FileNames.ToList());
            }
        }

        private static List<string> ExpandDroppedPaths(IEnumerable<string> paths)
        {
            var result = new List<string>();
            if (paths == null) return result;
            foreach (var p in paths)
            {
                if (string.IsNullOrWhiteSpace(p)) continue;
                if (File.Exists(p))
                {
                    result.Add(p);
                }
                else if (Directory.Exists(p))
                {
                    try { result.AddRange(Directory.GetFiles(p, "*", SearchOption.AllDirectories)); }
                    catch { }
                }
            }
            return result;
        }

        // -------------------- SENDER LOGIC --------------------

        private void SelectFilesAndStart(List<string> paths)
        {
            var resolved = new List<SelectedFile>();
            for (int i = 0; i < paths.Count; i++)
            {
                var fi = new FileInfo(paths[i]);
                if (!fi.Exists) continue;
                resolved.Add(new SelectedFile
                {
                    Id = "f" + i,
                    FullPath = fi.FullName,
                    Name = fi.Name,
                    Size = fi.Length,
                    MimeType = FormatUtil.GuessMimeType(fi.Name)
                });
            }
            if (resolved.Count == 0) return;

            StopSendingSession();
            _selectedFiles = resolved;
            StartSendingSession();
        }

        private static string GenerateSessionCode()
        {
            const string chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
            byte[] buf = new byte[8];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(buf);
            char[] outChars = new char[8];
            for (int i = 0; i < 8; i++) outChars[i] = chars[buf[i] % chars.Length];
            return new string(outChars);
        }

        private void StartSendingSession()
        {
            StopSendingSession();
            if (_selectedFiles.Count == 0) return;

            string lanIp = NetworkHelper.GetBestLanIpv4();
            if (string.IsNullOrWhiteSpace(lanIp))
            {
                _sendPhase = SendPhase.Error;
                _sendError = "Not connected to a network. Connect your PC to Wi-Fi or Ethernet (or join your phone's Hotspot).";
                RenderActiveTab();
                return;
            }

            try
            {
                int port = NetworkHelper.FindFreePort();
                string token = GenerateSessionCode();
                long totalSize = _selectedFiles.Sum(f => f.Size);

                _sendPayload = new ConnectionPayload
                {
                    Mode = TransferMode.LAN,
                    Host = lanIp,
                    Port = port,
                    Token = token,
                    DeviceName = _deviceAlias,
                    FileCount = _selectedFiles.Count,
                    TotalSize = totalSize,
                    Tls = true,
                    Fingerprint = TlsHelper.Fingerprint
                };

                _activeServer = new FileTransferServer(
                    port: port,
                    token: token,
                    deviceName: _deviceAlias,
                    files: _selectedFiles,
                    onProgress: progress =>
                    {
                        _lastSendProgressTicks = Environment.TickCount;
                        Dispatcher.BeginInvoke(new Action(() =>
                        {
                            if (_sendPhase == SendPhase.Ready || _sendPhase == SendPhase.Sending)
                            {
                                _sendPhase = SendPhase.Sending;
                                _sendProgress = progress;
                                RenderActiveTab();
                            }
                        }));
                    },
                    onCompleted: () =>
                    {
                        Dispatcher.BeginInvoke(new Action(() =>
                        {
                            if (_sendPhase == SendPhase.Ready || _sendPhase == SendPhase.Sending)
                            {
                                _completedSentCount = _selectedFiles.Count;
                                _sendPhase = SendPhase.Completed;
                                RenderActiveTab();
                                Task.Delay(1500).ContinueWith(_ =>
                                {
                                    Dispatcher.BeginInvoke(new Action(() =>
                                    {
                                        if (_sendPhase == SendPhase.Completed) StopSendingSession();
                                    }));
                                });
                            }
                        }));
                    },
                    onAborted: () =>
                    {
                        Dispatcher.BeginInvoke(new Action(RevertSendingToReady));
                    });

                _activeServer.Start();
                _activeSendToken = token;
                _invitedPeers.Clear();
                _inviteFeedback = null;
                _lastSendProgressTicks = Environment.TickCount;
                _readyIdleSinceTicks = Environment.TickCount;
                _sendPhase = SendPhase.Ready;
                RenderActiveTab();
            }
            catch (Exception ex)
            {
                StopSendingSession();
                _sendPhase = SendPhase.Error;
                _sendError = ex.Message;
                RenderActiveTab();
            }
        }

        private void RevertSendingToReady()
        {
            if (_sendPhase != SendPhase.Sending) return;
            _activeServer?.ResetProgress();
            _readyIdleSinceTicks = Environment.TickCount;
            _sendPhase = SendPhase.Ready;
            RenderActiveTab();
        }

        private void StopSendingSession()
        {
            string tokenToCancel = _activeSendToken;
            var peersToNotify = _invitedPeers.ToList();
            _activeSendToken = null;
            _invitedPeers.Clear();

            if (!string.IsNullOrWhiteSpace(tokenToCancel) && peersToNotify.Count > 0)
            {
                foreach (var p in peersToNotify)
                {
                    NearbyDiscoveryManager.SendCancelAsync(p, tokenToCancel);
                }
            }

            try { _activeServer?.Stop(); } catch { }
            _activeServer = null;
        }

        private void ResetSend()
        {
            StopSendingSession();
            _selectedFiles.Clear();
            _sendPayload = null;
            _sendProgress = null;
            _sendPhase = SendPhase.Idle;
            RenderActiveTab();
        }

        private async void InvitePeer(NearbyPeer peer)
        {
            if (_sendPhase != SendPhase.Ready || _sendPayload == null || _invitingPeerId != null) return;

            _readyIdleSinceTicks = Environment.TickCount;
            _invitingPeerId = peer.Id;
            _inviteFeedback = null;
            RenderActiveTab();

            // Only inline manifest for <= 50 files so /invite never hits size cap;
            // larger batches automatically fetch full list via GET /manifest.
            TransferManifest inlineManifest = _selectedFiles.Count <= 50
                ? new TransferManifest
                {
                    DeviceName = _sendPayload.DeviceName,
                    TotalSize = _sendPayload.TotalSize,
                    Files = _selectedFiles.Select(f => new RemoteFileItem
                    {
                        Id = f.Id,
                        Name = f.Name,
                        Size = f.Size,
                        MimeType = f.MimeType
                    }).ToList()
                }
                : null;

            // Pick the PC's local IP matching the target peer's exact subnet (e.g. 192.168.137.1 for Hotspot clients)
            string matchedHost = NetworkHelper.GetLocalIpForPeer(peer.Ip) ?? _sendPayload.Host;
            var peerPayload = new ConnectionPayload
            {
                Version = _sendPayload.Version,
                Mode = _sendPayload.Mode,
                Host = matchedHost,
                Port = _sendPayload.Port,
                Token = _sendPayload.Token,
                DeviceName = _sendPayload.DeviceName,
                FileCount = _sendPayload.FileCount,
                TotalSize = _sendPayload.TotalSize,
                Tls = true,
                Fingerprint = TlsHelper.Fingerprint
            };

            bool ok = await NearbyDiscoveryManager.SendInviteAsync(peer, peerPayload, inlineManifest);
            if (ok)
            {
                if (!_invitedPeers.Any(p => p.Id == peer.Id))
                {
                    _invitedPeers.Add(peer);
                }
            }
            else
            {
                ShowInviteFeedback("Could not reach " + peer.Alias + ". Try again or use Connect by IP.");
            }

            _invitingPeerId = null;
            RenderActiveTab();
        }

        private void ShowInviteFeedback(string message)
        {
            _inviteFeedback = message;
            int seq = ++_inviteFeedbackSeq;
            Task.Delay(4500).ContinueWith(_ =>
            {
                Dispatcher.BeginInvoke(new Action(() =>
                {
                    if (_inviteFeedbackSeq == seq)
                    {
                        _inviteFeedback = null;
                        if (_selectedTab == 0) RenderActiveTab();
                    }
                }));
            });
        }

        private void ConnectManually()
        {
            string trimmed = (_manualAddrText ?? "").Trim().Replace("http://", "").Replace("https://", "");
            string[] parts = trimmed.Split(':');
            int port;
            string code = (_manualCodeText ?? "").Trim().ToUpperInvariant();
            if (parts.Length != 2 || string.IsNullOrWhiteSpace(parts[0]) || !int.TryParse(parts[1].Trim(), out port) || port < 1 || port > 65535)
            {
                _manualErrorText = "Enter address as IP:Port (e.g. 192.168.1.20:49152)";
                RenderActiveTab();
                return;
            }
            if (string.IsNullOrWhiteSpace(code))
            {
                _manualErrorText = "Enter the 8-character session code";
                RenderActiveTab();
                return;
            }

            _manualErrorText = "";
            _showManualConnect = false;
            var payload = new ConnectionPayload
            {
                Mode = TransferMode.LAN,
                Host = parts[0].Trim(),
                Port = port,
                Token = code,
                DeviceName = parts[0].Trim(),
                FileCount = 1,
                TotalSize = 0
            };
            OnIncomingInvite(payload, null);
        }

        // -------------------- RECEIVER LOGIC --------------------

        private async void OnIncomingInvite(ConnectionPayload payload, TransferManifest preloadedManifest)
        {
            if (_receivePhase == ReceivePhase.Downloading) return;
            if (_pendingPayload != null &&
                _pendingPayload.Token == payload.Token &&
                (_receivePhase == ReceivePhase.Connecting || _receivePhase == ReceivePhase.Confirming))
            {
                return;
            }

            // Bring window forward & switch to Receive tab
            if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
            Activate();
            System.Media.SystemSounds.Asterisk.Play();
            _selectedTab = 1;
            UpdateTabVisuals();

            _receiveCts?.Cancel();
            _pendingPayload = payload;

            if (preloadedManifest != null)
            {
                _pendingManifest = preloadedManifest;
                _receivePhase = ReceivePhase.Confirming;
                RenderActiveTab();
                return;
            }

            _receivePhase = ReceivePhase.Connecting;
            _receiveMessage = "Connecting to " + payload.DeviceName + "...";
            RenderActiveTab();

            try
            {
                var manifest = await FileTransferClient.FetchManifestAsync(payload);
                _pendingManifest = manifest;
                _receivePhase = ReceivePhase.Confirming;
                RenderActiveTab();
            }
            catch (Exception ex)
            {
                _pendingPayload = null;
                _pendingManifest = null;
                _receivePhase = ReceivePhase.Error;
                _receiveMessage = "Could not reach " + payload.DeviceName + ". (" + ex.Message + ")";
                RenderActiveTab();
            }
        }

        private async void AcceptIncomingTransfer()
        {
            if (_pendingPayload == null || _pendingManifest == null) return;
            var payload = _pendingPayload;
            var manifest = _pendingManifest;

            _receiveCts?.Cancel();
            _receiveCts = new CancellationTokenSource();
            var ct = _receiveCts.Token;

            _receivePhase = ReceivePhase.Downloading;
            _receiveProgress = new TransferProgress
            {
                TotalFiles = manifest.Files.Count,
                TotalBytes = manifest.TotalSize
            };
            RenderActiveTab();

            try
            {
                var saved = await FileTransferClient.DownloadAllFilesAsync(
                    payload,
                    manifest,
                    progress =>
                    {
                        Dispatcher.BeginInvoke(new Action(() =>
                        {
                            if (_receivePhase == ReceivePhase.Downloading)
                            {
                                _receiveProgress = progress;
                                RenderActiveTab();
                            }
                        }));
                    },
                    ct);

                _pendingPayload = null;
                _pendingManifest = null;
                _receivedFiles = saved;
                _receivePhase = ReceivePhase.Completed;
                RenderActiveTab();
            }
            catch (OperationCanceledException)
            {
                DeclineOrResetReceive();
            }
            catch (Exception ex)
            {
                _pendingPayload = null;
                _pendingManifest = null;
                _receivePhase = ReceivePhase.Error;
                _receiveMessage = ex.Message;
                RenderActiveTab();
            }
        }

        private void DeclineOrResetReceive()
        {
            _receiveCts?.Cancel();
            _receiveCts = null;
            _pendingPayload = null;
            _pendingManifest = null;
            _receiveProgress = null;
            _receivePhase = ReceivePhase.Waiting;
            RenderActiveTab();
        }

        // -------------------- MINIMALIST UI RENDERING --------------------

        private void RenderActiveTab()
        {
            _bodyHost.Content = _selectedTab == 0 ? BuildSendView() : BuildReceiveView();
        }

        private UIElement BuildSendView()
        {
            var col = new StackPanel();

            if (_sendPhase == SendPhase.Idle)
            {
                var dropCard = CreateCard(new Thickness(24, 52, 24, 52));
                dropCard.Cursor = Cursors.Hand;
                dropCard.MouseLeftButtonUp += (s, e) => OpenFilePicker();

                var inner = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };
                var plusCircle = new Border
                {
                    Width = 60,
                    Height = 60,
                    CornerRadius = new CornerRadius(30),
                    Background = InkBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Child = new TextBlock
                    {
                        Text = "+",
                        FontSize = 28,
                        FontWeight = FontWeights.Light,
                        Foreground = Brushes.White,
                        HorizontalAlignment = HorizontalAlignment.Center,
                        VerticalAlignment = VerticalAlignment.Center,
                        Margin = new Thickness(0, -3, 0, 0)
                    }
                };
                inner.Children.Add(plusCircle);
                inner.Children.Add(new TextBlock
                {
                    Text = "Select or drop files to send",
                    FontSize = 16,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = InkBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 18, 0, 5)
                });
                inner.Children.Add(new TextBlock
                {
                    Text = "1-Tap Nearby Send over Wi-Fi / LAN",
                    FontSize = 12.5,
                    Foreground = MutedBrush,
                    HorizontalAlignment = HorizontalAlignment.Center
                });
                dropCard.Child = inner;
                col.Children.Add(dropCard);

                if (_nearbyPeers.Count > 0)
                {
                    var row = new StackPanel
                    {
                        Orientation = Orientation.Horizontal,
                        HorizontalAlignment = HorizontalAlignment.Center,
                        Margin = new Thickness(0, 20, 0, 0)
                    };
                    row.Children.Add(CreateDot(SuccessBrush));
                    row.Children.Add(new TextBlock
                    {
                        Text = "Nearby: " + string.Join(", ", _nearbyPeers.Select(p => p.Alias)),
                        FontSize = 12.5,
                        Foreground = MutedBrush,
                        TextTrimming = TextTrimming.CharacterEllipsis,
                        MaxWidth = 340
                    });
                    col.Children.Add(row);
                }
                return col;
            }

            if (_sendPhase == SendPhase.Ready || _sendPhase == SendPhase.Sending)
            {
                // Selected files summary + Nearby UDP targets card
                var card = CreateCard(new Thickness(24));
                var inner = new StackPanel();

                string fileWord = _sendPayload.FileCount == 1 ? "file" : "files";
                inner.Children.Add(new TextBlock
                {
                    Text = _sendPayload.FileCount + " " + fileWord + " · " + FormatUtil.FormatFileSize(_sendPayload.TotalSize),
                    FontSize = 18,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = InkBrush
                });

                var allIps = NetworkHelper.GetActiveLanInterfaces().Select(n => n.LocalIp.ToString()).Distinct().ToList();
                string ipSummary = allIps.Count > 1
                    ? "TLS · " + string.Join(" / ", allIps) + " :" + _sendPayload.Port + " · Code " + _sendPayload.Token
                    : "TLS · " + _sendPayload.Host + ":" + _sendPayload.Port + " · Code " + _sendPayload.Token;

                var subRow = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 5, 0, 14) };
                subRow.Children.Add(CreateDot(SuccessBrush));
                subRow.Children.Add(new TextBlock
                {
                    Text = ipSummary,
                    FontSize = 11.5,
                    Foreground = MutedBrush,
                    TextWrapping = TextWrapping.Wrap,
                    MaxWidth = 310,
                    Cursor = Cursors.Hand,
                    ToolTip = "Click to copy IP:Port and Code"
                });
                subRow.MouseLeftButtonUp += (s, e) =>
                {
                    try { Clipboard.SetText(_sendPayload.Host + ":" + _sendPayload.Port + " " + _sendPayload.Token); } catch { }
                    ShowInviteFeedback("Copied " + _sendPayload.Host + ":" + _sendPayload.Port + " · " + _sendPayload.Token);
                    RenderActiveTab();
                };
                inner.Children.Add(subRow);

                foreach (var f in _selectedFiles.Take(4))
                {
                    var fRow = new Grid { Margin = new Thickness(0, 3, 0, 3) };
                    fRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    fRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                    var fn = new TextBlock
                    {
                        Text = f.Name,
                        FontSize = 13,
                        Foreground = InkBrush,
                        TextTrimming = TextTrimming.CharacterEllipsis
                    };
                    Grid.SetColumn(fn, 0);
                    fRow.Children.Add(fn);

                    var sz = new TextBlock
                    {
                        Text = FormatUtil.FormatFileSize(f.Size),
                        FontSize = 11.5,
                        Foreground = MutedBrush,
                        Margin = new Thickness(12, 0, 0, 0)
                    };
                    Grid.SetColumn(sz, 1);
                    fRow.Children.Add(sz);
                    inner.Children.Add(fRow);
                }
                if (_selectedFiles.Count > 4)
                {
                    inner.Children.Add(new TextBlock
                    {
                        Text = "+" + (_selectedFiles.Count - 4) + " more",
                        FontSize = 11.5,
                        Foreground = MutedBrush,
                        Margin = new Thickness(0, 3, 0, 0)
                    });
                }

                inner.Children.Add(new Border { Height = 1, Background = HairlineBrush, Margin = new Thickness(0, 14, 0, 14) });

                if (_sendPhase == SendPhase.Ready)
                {
                    inner.Children.Add(new TextBlock
                    {
                        Text = _nearbyPeers.Count > 0 ? "Tap a device to send" : "Searching for nearby devices on LAN...",
                        FontSize = 12,
                        FontWeight = FontWeights.Medium,
                        Foreground = MutedBrush,
                        Margin = new Thickness(0, 0, 0, 10)
                    });

                    if (_nearbyPeers.Count > 0)
                    {
                        var peerWrap = new WrapPanel();
                        foreach (var peer in _nearbyPeers)
                        {
                            bool inviting = _invitingPeerId == peer.Id;
                            var chipRow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
                            chipRow.Children.Add(CreateDot(inviting ? AccentBrush : SuccessBrush));
                            chipRow.Children.Add(new TextBlock
                            {
                                Text = inviting ? "Inviting..." : peer.Alias,
                                FontSize = 13,
                                FontWeight = FontWeights.Medium,
                                Foreground = InkBrush
                            });

                            var chip = new Border
                            {
                                Background = SurfaceVarBrush,
                                BorderBrush = inviting ? AccentBrush : HairlineBrush,
                                BorderThickness = new Thickness(1),
                                CornerRadius = new CornerRadius(14),
                                Padding = new Thickness(14, 9, 14, 9),
                                Margin = new Thickness(0, 0, 8, 8),
                                Cursor = _invitingPeerId == null ? Cursors.Hand : Cursors.Arrow,
                                Child = chipRow
                            };
                            var captured = peer;
                            chip.MouseLeftButtonUp += (s, e) => InvitePeer(captured);
                            peerWrap.Children.Add(chip);
                        }
                        inner.Children.Add(peerWrap);
                    }

                    if (!string.IsNullOrEmpty(_inviteFeedback))
                    {
                        inner.Children.Add(new TextBlock
                        {
                            Text = _inviteFeedback,
                            FontSize = 11.5,
                            Foreground = _inviteFeedback.StartsWith("Copied") ? SuccessBrush : DangerBrush,
                            TextWrapping = TextWrapping.Wrap,
                            Margin = new Thickness(0, 6, 0, 0)
                        });
                    }
                }

                if (_sendPhase == SendPhase.Sending && _sendProgress != null)
                {
                    inner.Children.Add(BuildProgressBar(_sendProgress.Fraction, new Thickness(0, 4, 0, 8)));
                    var pRow = new Grid();
                    pRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    pRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                    var fnText = new TextBlock
                    {
                        Text = _sendProgress.CurrentFileName,
                        FontSize = 12,
                        Foreground = MutedBrush,
                        TextTrimming = TextTrimming.CharacterEllipsis
                    };
                    Grid.SetColumn(fnText, 0);
                    pRow.Children.Add(fnText);

                    var spText = new TextBlock
                    {
                        Text = FormatUtil.FormatFileSize(_sendProgress.BytesPerSecond) + "/s",
                        FontSize = 12,
                        FontWeight = FontWeights.Medium,
                        Foreground = InkBrush,
                        Margin = new Thickness(8, 0, 0, 0)
                    };
                    Grid.SetColumn(spText, 1);
                    pRow.Children.Add(spText);
                    inner.Children.Add(pRow);
                }

                card.Child = inner;
                col.Children.Add(card);

                // Bottom buttons: Cancel | Change files
                var btnGrid = new Grid { Margin = new Thickness(0, 14, 0, 0) };
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var cancelBtn = CreateButton("Cancel", primary: false, onClick: ResetSend);
                Grid.SetColumn(cancelBtn, 0);
                btnGrid.Children.Add(cancelBtn);

                var changeBtn = CreateButton("Change files", primary: true, onClick: OpenFilePicker);
                Grid.SetColumn(changeBtn, 2);
                btnGrid.Children.Add(changeBtn);

                col.Children.Add(btnGrid);
                return col;
            }

            if (_sendPhase == SendPhase.Completed)
            {
                string fw = _completedSentCount == 1 ? "file" : "files";
                col.Children.Add(BuildDoneBlock(
                    title: "Sent " + _completedSentCount + " " + fw,
                    subtitle: "Transfer complete",
                    primaryLabel: "Send more",
                    onPrimary: ResetSend));
                return col;
            }

            // Error
            var errCard = CreateCard(new Thickness(24));
            var errStack = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };
            errStack.Children.Add(new TextBlock
            {
                Text = _sendError,
                FontSize = 13.5,
                Foreground = InkBrush,
                TextWrapping = TextWrapping.Wrap,
                TextAlignment = TextAlignment.Center,
                Margin = new Thickness(0, 0, 0, 18)
            });
            errStack.Children.Add(CreateButton("Retry", primary: true, onClick: StartSendingSession, width: 130));
            errCard.Child = errStack;
            col.Children.Add(errCard);
            return col;
        }

        private UIElement BuildReceiveView()
        {
            var col = new StackPanel();

            if (_receivePhase == ReceivePhase.Waiting)
            {
                var card = CreateCard(new Thickness(24, 48, 24, 44));
                var inner = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };

                inner.Children.Add(BuildMiniDuckBadge(56));
                inner.Children.Add(new TextBlock
                {
                    Text = "Ready to receive",
                    FontSize = 17,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = InkBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 18, 0, 8)
                });

                var visRow = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center };
                visRow.Children.Add(CreateDot(SuccessBrush));
                visRow.Children.Add(new TextBlock
                {
                    Text = "Visible as " + _deviceAlias,
                    FontSize = 13,
                    FontWeight = FontWeights.Medium,
                    Foreground = InkBrush
                });
                inner.Children.Add(visRow);

                var activeIps = NetworkHelper.GetActiveLanInterfaces().Select(n => n.LocalIp.ToString()).Distinct().ToList();
                inner.Children.Add(new TextBlock
                {
                    Text = activeIps.Count == 0
                        ? "Connect to Wi-Fi or Ethernet to receive files"
                        : "Tap this PC from DuckSend on Android or PC (" + string.Join(" / ", activeIps) + ")",
                    FontSize = 12,
                    Foreground = MutedBrush,
                    TextAlignment = TextAlignment.Center,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 8, 0, 0)
                });

                card.Child = inner;
                col.Children.Add(card);

                var linksRow = new StackPanel
                {
                    Orientation = Orientation.Horizontal,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 16, 0, 0)
                };

                var manualLink = new TextBlock
                {
                    Text = _showManualConnect ? "Hide manual IP" : "Connect by IP",
                    FontSize = 12.5,
                    FontWeight = FontWeights.Medium,
                    Foreground = InkBrush,
                    Cursor = Cursors.Hand
                };
                manualLink.MouseLeftButtonUp += (s, e) =>
                {
                    _showManualConnect = !_showManualConnect;
                    _manualErrorText = "";
                    RenderActiveTab();
                };
                linksRow.Children.Add(manualLink);

                linksRow.Children.Add(new TextBlock
                {
                    Text = "  ·  ",
                    FontSize = 12.5,
                    Foreground = MutedBrush
                });

                var openFolderLink = new TextBlock
                {
                    Text = "Open Downloads\\DuckSend",
                    FontSize = 12.5,
                    FontWeight = FontWeights.Medium,
                    Foreground = MutedBrush,
                    Cursor = Cursors.Hand
                };
                openFolderLink.MouseLeftButtonUp += (s, e) => OpenDownloadsFolder();
                linksRow.Children.Add(openFolderLink);
                col.Children.Add(linksRow);

                if (_showManualConnect)
                {
                    var manualCard = CreateCard(new Thickness(18));
                    manualCard.Margin = new Thickness(0, 14, 0, 0);
                    var mStack = new StackPanel();

                    mStack.Children.Add(new TextBlock
                    {
                        Text = "Sender IP:Port (e.g. 192.168.1.20:49152)",
                        FontSize = 11.5,
                        Foreground = MutedBrush,
                        Margin = new Thickness(0, 0, 0, 4)
                    });
                    var addrBox = new TextBox
                    {
                        Text = _manualAddrText,
                        FontSize = 13,
                        Padding = new Thickness(10, 7, 10, 7),
                        BorderBrush = HairlineBrush,
                        BorderThickness = new Thickness(1)
                    };
                    addrBox.TextChanged += (s, e) => _manualAddrText = addrBox.Text;
                    mStack.Children.Add(addrBox);

                    mStack.Children.Add(new TextBlock
                    {
                        Text = "Session code",
                        FontSize = 11.5,
                        Foreground = MutedBrush,
                        Margin = new Thickness(0, 10, 0, 4)
                    });
                    var codeBox = new TextBox
                    {
                        Text = _manualCodeText,
                        FontSize = 13,
                        Padding = new Thickness(10, 7, 10, 7),
                        BorderBrush = HairlineBrush,
                        BorderThickness = new Thickness(1)
                    };
                    codeBox.TextChanged += (s, e) => _manualCodeText = codeBox.Text;
                    mStack.Children.Add(codeBox);

                    if (!string.IsNullOrEmpty(_manualErrorText))
                    {
                        mStack.Children.Add(new TextBlock
                        {
                            Text = _manualErrorText,
                            FontSize = 11.5,
                            Foreground = DangerBrush,
                            TextWrapping = TextWrapping.Wrap,
                            Margin = new Thickness(0, 8, 0, 0)
                        });
                    }

                    var connBtn = CreateButton("Connect", primary: true, onClick: ConnectManually);
                    connBtn.Margin = new Thickness(0, 12, 0, 0);
                    mStack.Children.Add(connBtn);

                    manualCard.Child = mStack;
                    col.Children.Add(manualCard);
                }
                return col;
            }

            if (_receivePhase == ReceivePhase.Connecting)
            {
                var card = CreateCard(new Thickness(24, 44, 24, 36));
                var inner = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };
                inner.Children.Add(new TextBlock
                {
                    Text = _receiveMessage,
                    FontSize = 14,
                    Foreground = MutedBrush,
                    TextAlignment = TextAlignment.Center,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 0, 0, 18)
                });
                inner.Children.Add(CreateButton("Cancel", primary: false, onClick: DeclineOrResetReceive, width: 120));
                card.Child = inner;
                col.Children.Add(card);
                return col;
            }

            if (_receivePhase == ReceivePhase.Confirming && _pendingManifest != null)
            {
                var m = _pendingManifest;
                string fw = m.Files.Count == 1 ? "file" : "files";
                var card = CreateCard(new Thickness(24));
                var inner = new StackPanel();

                inner.Children.Add(new TextBlock
                {
                    Text = m.DeviceName,
                    FontSize = 19,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = InkBrush
                });
                inner.Children.Add(new TextBlock
                {
                    Text = m.Files.Count + " " + fw + " · " + FormatUtil.FormatFileSize(m.TotalSize),
                    FontSize = 12.5,
                    Foreground = MutedBrush,
                    Margin = new Thickness(0, 3, 0, 16)
                });

                inner.Children.Add(new Border { Height = 1, Background = HairlineBrush, Margin = new Thickness(0, 0, 0, 12) });

                foreach (var f in m.Files.Take(5))
                {
                    var fRow = new Grid { Margin = new Thickness(0, 4, 0, 4) };
                    fRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    fRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                    var nameTb = new TextBlock
                    {
                        Text = f.Name,
                        FontSize = 13.5,
                        Foreground = InkBrush,
                        TextTrimming = TextTrimming.CharacterEllipsis
                    };
                    Grid.SetColumn(nameTb, 0);
                    fRow.Children.Add(nameTb);

                    var szTb = new TextBlock
                    {
                        Text = FormatUtil.FormatFileSize(f.Size),
                        FontSize = 12,
                        Foreground = MutedBrush,
                        Margin = new Thickness(12, 0, 0, 0)
                    };
                    Grid.SetColumn(szTb, 1);
                    fRow.Children.Add(szTb);
                    inner.Children.Add(fRow);
                }

                if (m.Files.Count > 5)
                {
                    inner.Children.Add(new TextBlock
                    {
                        Text = "+" + (m.Files.Count - 5) + " more",
                        FontSize = 12,
                        Foreground = MutedBrush,
                        Margin = new Thickness(0, 4, 0, 0)
                    });
                }

                var btnGrid = new Grid { Margin = new Thickness(0, 22, 0, 0) };
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var decBtn = CreateButton("Decline", primary: false, onClick: DeclineOrResetReceive);
                Grid.SetColumn(decBtn, 0);
                btnGrid.Children.Add(decBtn);

                var accBtn = CreateButton("Accept", primary: true, onClick: AcceptIncomingTransfer);
                Grid.SetColumn(accBtn, 2);
                btnGrid.Children.Add(accBtn);

                inner.Children.Add(btnGrid);
                card.Child = inner;
                col.Children.Add(card);
                return col;
            }

            if (_receivePhase == ReceivePhase.Downloading && _receiveProgress != null)
            {
                int pct = Math.Max(0, Math.Min(100, (int)(_receiveProgress.Fraction * 100)));
                var card = CreateCard(new Thickness(24, 38, 24, 32));
                var inner = new StackPanel();

                inner.Children.Add(new TextBlock
                {
                    Text = pct + "%",
                    FontSize = 44,
                    FontWeight = FontWeights.Light,
                    Foreground = InkBrush,
                    HorizontalAlignment = HorizontalAlignment.Center
                });

                inner.Children.Add(BuildProgressBar(_receiveProgress.Fraction, new Thickness(0, 18, 0, 12)));

                var row = new Grid();
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var fn = new TextBlock
                {
                    Text = string.IsNullOrEmpty(_receiveProgress.CurrentFileName) ? "Receiving..." : _receiveProgress.CurrentFileName,
                    FontSize = 12,
                    Foreground = MutedBrush,
                    TextTrimming = TextTrimming.CharacterEllipsis
                };
                Grid.SetColumn(fn, 0);
                row.Children.Add(fn);

                var sp = new TextBlock
                {
                    Text = FormatUtil.FormatFileSize(_receiveProgress.BytesPerSecond) + "/s",
                    FontSize = 12,
                    FontWeight = FontWeights.Medium,
                    Foreground = InkBrush,
                    Margin = new Thickness(10, 0, 0, 0)
                };
                Grid.SetColumn(sp, 1);
                row.Children.Add(sp);
                inner.Children.Add(row);

                card.Child = inner;
                col.Children.Add(card);
                return col;
            }

            if (_receivePhase == ReceivePhase.Completed)
            {
                string fw = _receivedFiles.Count == 1 ? "file" : "files";
                col.Children.Add(BuildDoneBlock(
                    title: "Received " + _receivedFiles.Count + " " + fw,
                    subtitle: "Saved to Downloads\\DuckSend",
                    primaryLabel: "Open Downloads",
                    onPrimary: OpenDownloadsFolder,
                    secondaryLabel: "Receive more",
                    onSecondary: DeclineOrResetReceive));
                return col;
            }

            // Error
            var errCard = CreateCard(new Thickness(24));
            var errStack = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };
            errStack.Children.Add(new TextBlock
            {
                Text = _receiveMessage,
                FontSize = 13.5,
                Foreground = InkBrush,
                TextWrapping = TextWrapping.Wrap,
                TextAlignment = TextAlignment.Center,
                Margin = new Thickness(0, 0, 0, 18)
            });
            errStack.Children.Add(CreateButton("Try again", primary: true, onClick: DeclineOrResetReceive, width: 130));
            errCard.Child = errStack;
            col.Children.Add(errCard);
            return col;
        }

        private UIElement BuildDoneBlock(
            string title,
            string subtitle,
            string primaryLabel,
            Action onPrimary,
            string secondaryLabel = null,
            Action onSecondary = null)
        {
            var card = CreateCard(new Thickness(24, 42, 24, 34));
            var stack = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center };

            var checkCircle = new Border
            {
                Width = 58,
                Height = 58,
                CornerRadius = new CornerRadius(29),
                Background = SuccessSoftBrush,
                HorizontalAlignment = HorizontalAlignment.Center,
                Child = new TextBlock
                {
                    Text = "✓",
                    FontSize = 26,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = SuccessBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center
                }
            };
            stack.Children.Add(checkCircle);
            stack.Children.Add(new TextBlock
            {
                Text = title,
                FontSize = 19,
                FontWeight = FontWeights.SemiBold,
                Foreground = InkBrush,
                HorizontalAlignment = HorizontalAlignment.Center,
                Margin = new Thickness(0, 18, 0, 5)
            });
            stack.Children.Add(new TextBlock
            {
                Text = subtitle,
                FontSize = 12.5,
                Foreground = MutedBrush,
                HorizontalAlignment = HorizontalAlignment.Center,
                Margin = new Thickness(0, 0, 0, 24)
            });

            if (secondaryLabel != null && onSecondary != null)
            {
                var grid = new Grid { Width = 310 };
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var sec = CreateButton(secondaryLabel, primary: false, onClick: onSecondary);
                Grid.SetColumn(sec, 0);
                grid.Children.Add(sec);

                var pri = CreateButton(primaryLabel, primary: true, onClick: onPrimary);
                Grid.SetColumn(pri, 2);
                grid.Children.Add(pri);
                stack.Children.Add(grid);
            }
            else
            {
                stack.Children.Add(CreateButton(primaryLabel, primary: true, onClick: onPrimary, width: 150));
            }

            card.Child = stack;
            return card;
        }

        private static Border CreateCard(Thickness padding)
        {
            return new Border
            {
                Background = SurfaceBrush,
                BorderBrush = HairlineBrush,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(22),
                Padding = padding
            };
        }

        private static UIElement CreateDot(Brush color)
        {
            return new Ellipse
            {
                Width = 7,
                Height = 7,
                Fill = color,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(0, 0, 7, 0)
            };
        }

        private static UIElement BuildProgressBar(double fraction, Thickness margin)
        {
            var track = new Border
            {
                Height = 5,
                CornerRadius = new CornerRadius(2.5),
                Background = SurfaceVarBrush,
                Margin = margin,
                ClipToBounds = true
            };
            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(0.001, fraction), GridUnitType.Star) });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(0.001, 1.0 - fraction), GridUnitType.Star) });

            var fill = new Border { Background = AccentBrush, CornerRadius = new CornerRadius(2.5) };
            Grid.SetColumn(fill, 0);
            grid.Children.Add(fill);
            track.Child = grid;
            return track;
        }

        private static Border CreateButton(string text, bool primary, Action onClick, double width = double.NaN)
        {
            var btn = new Border
            {
                Height = 44,
                Width = width,
                CornerRadius = new CornerRadius(12),
                Background = primary ? InkBrush : SurfaceBrush,
                BorderBrush = primary ? InkBrush : HairlineBrush,
                BorderThickness = new Thickness(1),
                Cursor = Cursors.Hand,
                Child = new TextBlock
                {
                    Text = text,
                    FontSize = 13.5,
                    FontWeight = FontWeights.Medium,
                    Foreground = primary ? Brushes.White : InkBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center
                }
            };
            btn.MouseLeftButtonUp += (s, e) => onClick?.Invoke();
            return btn;
        }

        private static void OpenDownloadsFolder()
        {
            try
            {
                string dir = NetworkHelper.GetDownloadsFolder();
                Process.Start(new ProcessStartInfo
                {
                    FileName = dir,
                    UseShellExecute = true
                });
            }
            catch { }
        }

        private void OnWindowClosed(object sender, EventArgs e)
        {
            _watchdogTimer?.Stop();
            StopSendingSession();
            _receiveCts?.Cancel();
            _discovery?.Dispose();
        }

        private static Brush BrushFromHex(string hex)
        {
            var b = (SolidColorBrush)new BrushConverter().ConvertFromString(hex);
            b.Freeze();
            return b;
        }
    }
}
