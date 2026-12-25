using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace DuckSend
{
    public sealed class LocalNicInfo
    {
        public IPAddress LocalIp;
        public IPAddress Mask;
        public IPAddress BroadcastIp;
        public string Name;
        public int Score;
    }

    public static class NetworkHelper
    {
        private static readonly string[] VirtualKeywords = new[]
        {
            "vethernet", "wsl", "hyper-v", "docker", "vmware", "virtualbox", "vbox", "loopback", "tailscale", "zerotier", "radmin", "hamachi", "npcap"
        };

        public static int FindFreePort()
        {
            var listener = new TcpListener(IPAddress.Any, 0);
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            listener.Stop();
            return port;
        }

        /// <summary>
        /// Returns ALL active non-virtual IPv4 interfaces (including Ethernet, Wi-Fi, AND
        /// Windows Mobile Hotspot / USB Wi-Fi Direct adapters like 192.168.137.1).
        /// </summary>
        public static List<LocalNicInfo> GetActiveLanInterfaces()
        {
            var results = new List<LocalNicInfo>();
            try
            {
                foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.OperationalStatus != OperationalStatus.Up) continue;
                    if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                        nic.NetworkInterfaceType == NetworkInterfaceType.Tunnel)
                        continue;

                    string desc = ((nic.Name ?? "") + " " + (nic.Description ?? "")).ToLowerInvariant();
                    bool isVirtual = VirtualKeywords.Any(k => desc.Contains(k));
                    bool isWindowsHotspot = desc.Contains("wi-fi direct") || desc.Contains("hosted network");

                    var props = nic.GetIPProperties();
                    bool hasIpv4Gateway = props.GatewayAddresses.Any(g =>
                        g?.Address != null &&
                        g.Address.AddressFamily == AddressFamily.InterNetwork &&
                        !IPAddress.Any.Equals(g.Address));

                    foreach (var ua in props.UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        if (IPAddress.IsLoopback(ua.Address)) continue;
                        string ipStr = ua.Address.ToString();
                        if (ipStr.StartsWith("169.254.")) continue; // Skip APIPA

                        // Skip virtual NICs (WSL/Docker/VMware) unless it's Windows Mobile Hotspot
                        if (isVirtual && !isWindowsHotspot) continue;

                        IPAddress mask = ua.IPv4Mask ?? IPAddress.Parse("255.255.255.0");
                        byte[] ipBytes = ua.Address.GetAddressBytes();
                        byte[] maskBytes = mask.GetAddressBytes();
                        byte[] bcastBytes = new byte[4];
                        for (int i = 0; i < 4; i++)
                            bcastBytes[i] = (byte)(ipBytes[i] | (~maskBytes[i]));

                        int score = 100;
                        if (isWindowsHotspot || ipStr == "192.168.137.1") score += 45;
                        if (hasIpv4Gateway) score += 50;
                        if (nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211) score += 30;
                        else if (nic.NetworkInterfaceType == NetworkInterfaceType.Ethernet) score += 20;
                        if (ipStr.StartsWith("192.168.") || ipStr.StartsWith("10.")) score += 10;

                        results.Add(new LocalNicInfo
                        {
                            LocalIp = ua.Address,
                            Mask = mask,
                            BroadcastIp = new IPAddress(bcastBytes),
                            Name = nic.Name ?? "LAN",
                            Score = score
                        });
                    }
                }
            }
            catch { }

            return results.OrderByDescending(r => r.Score).ToList();
        }

        public static string GetBestLanIpv4()
        {
            var best = GetActiveLanInterfaces().FirstOrDefault();
            return best?.LocalIp?.ToString();
        }

        /// <summary>
        /// Picks the PC's local IP on the EXACT same subnet as [peerIpStr] (e.g., returns
        /// 192.168.137.1 when inviting a phone at 192.168.137.85 on Windows Mobile Hotspot,
        /// and 192.168.182.97 when inviting a peer on Ethernet 192.168.182.x).
        /// </summary>
        public static string GetLocalIpForPeer(string peerIpStr)
        {
            IPAddress peerIp;
            if (IPAddress.TryParse(peerIpStr, out peerIp) && peerIp.AddressFamily == AddressFamily.InterNetwork)
            {
                byte[] peerBytes = peerIp.GetAddressBytes();
                foreach (var nic in GetActiveLanInterfaces())
                {
                    byte[] localBytes = nic.LocalIp.GetAddressBytes();
                    byte[] maskBytes = nic.Mask.GetAddressBytes();
                    bool sameSubnet = true;
                    for (int i = 0; i < 4; i++)
                    {
                        if ((peerBytes[i] & maskBytes[i]) != (localBytes[i] & maskBytes[i]))
                        {
                            sameSubnet = false;
                            break;
                        }
                    }
                    if (sameSubnet) return nic.LocalIp.ToString();
                }
            }
            return GetBestLanIpv4();
        }

        public static string GetDownloadsFolder()
        {
            string userProfile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            string downloads = Path.Combine(userProfile, "Downloads", "DuckSend");
            Directory.CreateDirectory(downloads);
            return downloads;
        }
    }

    /// <summary>
    /// Zero-config LAN discovery + 1-tap AirDrop-style invite over Wi-Fi/Ethernet,
    /// wire-compatible 100% with Android DuckSend (UDP 49494/49495 + HTTP POST /invite & /cancel).
    /// </summary>
    public sealed class NearbyDiscoveryManager : IDisposable
    {
        private const int DiscoveryPort = 49494;
        private const int PingPort = 49495;
        private const int BeaconIntervalMs = 800;
        private const int PingIntervalMs = 1800;
        private const long PeerTtlMs = 10_000;
        private const string AppMagic = "quickdrop_v1";

        private readonly string _deviceId;
        private readonly Func<string> _aliasProvider;
        private readonly Action<ConnectionPayload, TransferManifest> _onInviteReceived;
        private readonly Action<string> _onCancelReceived;
        private readonly Action<List<NearbyPeer>> _onPeersUpdated;

        private volatile bool _running;
        private TcpListener _inviteListener;
        private UdpClient _pingListener;
        private UdpClient _scanListener;

        public NearbyDiscoveryManager(
            string deviceId,
            Func<string> aliasProvider,
            Action<ConnectionPayload, TransferManifest> onInviteReceived,
            Action<string> onCancelReceived,
            Action<List<NearbyPeer>> onPeersUpdated)
        {
            _deviceId = deviceId;
            _aliasProvider = aliasProvider;
            _onInviteReceived = onInviteReceived;
            _onCancelReceived = onCancelReceived;
            _onPeersUpdated = onPeersUpdated;
        }

        public void Start()
        {
            if (_running) return;
            _running = true;

            _inviteListener = new TcpListener(IPAddress.Any, 0);
            _inviteListener.Start();
            int invitePort = ((IPEndPoint)_inviteListener.LocalEndpoint).Port;

            // 1. HTTP /invite and /cancel server
            Task.Run(() => RunInviteServerLoop(_inviteListener));

            // 2. Periodic UDP beacon broadcaster
            Task.Run(() => RunBeaconLoop(invitePort));

            // 3. UDP PING responder on 49495
            Task.Run(() => RunPingResponderLoop(invitePort));

            // 4. UDP scanner on 49494
            Task.Run(() => RunScannerLoop());

            // 5. Active UDP PING sender (0ms + 250ms burst + 1800ms periodic)
            Task.Run(() => RunPingSenderLoop());
        }

        public void Stop()
        {
            _running = false;
            try { _inviteListener?.Stop(); } catch { }
            try { _pingListener?.Close(); } catch { }
            try { _scanListener?.Close(); } catch { }
        }

        public void Dispose()
        {
            Stop();
        }

        private byte[] BuildBeaconBytes(int invitePort)
        {
            var json = JsonUtil.Serialize(new Dictionary<string, object>
            {
                ["app"] = AppMagic,
                ["type"] = "beacon",
                ["id"] = _deviceId,
                ["alias"] = _aliasProvider(),
                ["model"] = "Windows PC",
                ["port"] = invitePort,
                ["tls"] = true,
                ["fp"] = TlsHelper.Fingerprint
            });
            return Encoding.UTF8.GetBytes(json);
        }

        private void RunInviteServerLoop(TcpListener listener)
        {
            while (_running)
            {
                TcpClient client = null;
                try
                {
                    client = listener.AcceptTcpClient();
                }
                catch
                {
                    if (!_running) break;
                    continue;
                }

                Task.Run(() =>
                {
                    using (client)
                    {
                        try
                        {
                            client.ReceiveTimeout = 5000;
                            client.SendTimeout = 5000;
                            using (var ssl = TlsHelper.WrapServerStream(client.GetStream()))
                            {
                                var stream = new BufferedStream(ssl, 8192);
                                string reqLine = HttpStreamUtil.ReadAsciiLine(stream);
                                if (string.IsNullOrEmpty(reqLine)) return;

                                int contentLength = 0;
                                while (true)
                                {
                                    string line = HttpStreamUtil.ReadAsciiLine(stream);
                                    if (string.IsNullOrEmpty(line)) break;
                                    if (line.StartsWith("Content-Length:", StringComparison.OrdinalIgnoreCase))
                                    {
                                        int.TryParse(line.Substring(15).Trim(), out contentLength);
                                    }
                                }

                                ConnectionPayload payload = null;
                                TransferManifest inlineManifest = null;
                                string cancelledToken = null;
                                bool ok = false;

                                if (reqLine.StartsWith("POST /invite") && contentLength >= 1 && contentLength <= 524288)
                                {
                                    byte[] body = HttpStreamUtil.ReadExactBytes(stream, contentLength);
                                    if (body != null)
                                    {
                                        string bodyStr = Encoding.UTF8.GetString(body);
                                        var env = JsonUtil.DeserializeObject(bodyStr);
                                        if (env != null && env.ContainsKey("payload"))
                                        {
                                            payload = ConnectionPayload.FromDict(env["payload"] as IDictionary<string, object>);
                                            if (env.ContainsKey("manifest"))
                                            {
                                                inlineManifest = TransferManifest.FromDict(env["manifest"] as IDictionary<string, object>);
                                            }
                                        }
                                        else
                                        {
                                            payload = ConnectionPayload.FromDict(env);
                                        }
                                        ok = payload != null;
                                    }
                                }
                                else if (reqLine.StartsWith("POST /cancel") && contentLength >= 1 && contentLength <= 1024)
                                {
                                    byte[] body = HttpStreamUtil.ReadExactBytes(stream, contentLength);
                                    if (body != null)
                                    {
                                        var obj = JsonUtil.DeserializeObject(Encoding.UTF8.GetString(body));
                                        cancelledToken = JsonUtil.GetString(obj, "token", null);
                                        ok = !string.IsNullOrWhiteSpace(cancelledToken);
                                    }
                                }

                                string resp = ok
                                    ? "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                                    : "HTTP/1.1 400 Bad Request\r\nContent-Length: 3\r\nConnection: close\r\n\r\nBad";
                                byte[] respBytes = Encoding.ASCII.GetBytes(resp);
                                stream.Write(respBytes, 0, respBytes.Length);
                                stream.Flush();

                                if (payload != null) _onInviteReceived?.Invoke(payload, inlineManifest);
                                else if (cancelledToken != null) _onCancelReceived?.Invoke(cancelledToken);
                            }
                        }
                        catch { }
                    }
                });
            }
        }

        /// <summary>
        /// Sends a UDP packet out of EVERY active local network interface (Ethernet, Wi-Fi,
        /// USB Wi-Fi Mobile Hotspot 192.168.137.1, etc.) by binding each socket to its local IP.
        /// </summary>
        private static void BroadcastOnAllInterfaces(byte[] bytes, int targetPort)
        {
            var nics = NetworkHelper.GetActiveLanInterfaces();
            if (nics.Count == 0)
            {
                try
                {
                    using (var udp = new UdpClient { EnableBroadcast = true })
                        udp.Send(bytes, bytes.Length, new IPEndPoint(IPAddress.Broadcast, targetPort));
                }
                catch { }
                return;
            }

            foreach (var nic in nics)
            {
                try
                {
                    using (var udp = new UdpClient(new IPEndPoint(nic.LocalIp, 0)))
                    {
                        udp.EnableBroadcast = true;
                        try { udp.Send(bytes, bytes.Length, new IPEndPoint(nic.BroadcastIp, targetPort)); } catch { }
                        try { udp.Send(bytes, bytes.Length, new IPEndPoint(IPAddress.Broadcast, targetPort)); } catch { }
                    }
                }
                catch { }
            }
        }

        private void RunBeaconLoop(int invitePort)
        {
            while (_running)
            {
                try
                {
                    byte[] bytes = BuildBeaconBytes(invitePort);
                    BroadcastOnAllInterfaces(bytes, DiscoveryPort);
                }
                catch { }
                Thread.Sleep(BeaconIntervalMs);
            }
        }

        private void RunPingResponderLoop(int invitePort)
        {
            try
            {
                var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                sock.EnableBroadcast = true;
                sock.Bind(new IPEndPoint(IPAddress.Any, PingPort));
                _pingListener = new UdpClient { Client = sock };

                while (_running)
                {
                    try
                    {
                        IPEndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                        byte[] data = _pingListener.Receive(ref remote);
                        string msg = Encoding.UTF8.GetString(data);
                        if (msg.Contains(AppMagic))
                        {
                            byte[] reply = BuildBeaconBytes(invitePort);
                            _pingListener.Send(reply, reply.Length, new IPEndPoint(remote.Address, DiscoveryPort));
                        }
                    }
                    catch
                    {
                        if (!_running) break;
                    }
                }
            }
            catch { }
        }

        private void RunScannerLoop()
        {
            var peers = new ConcurrentDictionary<string, NearbyPeer>();
            try
            {
                var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                sock.EnableBroadcast = true;
                sock.ReceiveTimeout = 1000;
                sock.Bind(new IPEndPoint(IPAddress.Any, DiscoveryPort));
                _scanListener = new UdpClient { Client = sock };

                while (_running)
                {
                    try
                    {
                        IPEndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                        byte[] data = _scanListener.Receive(ref remote);
                        string raw = Encoding.UTF8.GetString(data);
                        var obj = JsonUtil.DeserializeObject(raw);
                        if (obj != null && JsonUtil.GetString(obj, "app", "") == AppMagic)
                        {
                            string peerId = JsonUtil.GetString(obj, "id", "");
                            string alias = JsonUtil.GetString(obj, "alias", "Nearby Device");
                            int port = JsonUtil.GetInt(obj, "port", 0);
                            string ip = remote.Address?.ToString();
                            if (!string.IsNullOrWhiteSpace(peerId) &&
                                peerId != _deviceId &&
                                !string.IsNullOrWhiteSpace(ip) &&
                                port > 0)
                            {
                                peers[peerId] = new NearbyPeer
                                {
                                    Id = peerId,
                                    Alias = alias,
                                    Model = JsonUtil.GetString(obj, "model", "Device"),
                                    Ip = ip,
                                    InvitePort = port,
                                    LastSeenTicks = Environment.TickCount,
                                    Fingerprint = JsonUtil.GetString(obj, "fp", null)
                                };
                            }
                        }
                    }
                    catch (SocketException)
                    {
                        if (!_running) break;
                    }
                    catch { }

                    int now = Environment.TickCount;
                    foreach (var kv in peers.ToArray())
                    {
                        if (unchecked(now - (int)kv.Value.LastSeenTicks) > PeerTtlMs)
                        {
                            NearbyPeer removed;
                            peers.TryRemove(kv.Key, out removed);
                        }
                    }

                    if (_running)
                    {
                        var sorted = peers.Values.OrderBy(p => p.Alias).ToList();
                        _onPeersUpdated?.Invoke(sorted);
                    }
                }
            }
            catch { }
        }

        private void RunPingSenderLoop()
        {
            byte[] pingBytes = Encoding.UTF8.GetBytes("{\"app\":\"" + AppMagic + "\",\"type\":\"ping\"}");
            bool burstDone = false;
            while (_running)
            {
                try { BroadcastOnAllInterfaces(pingBytes, PingPort); }
                catch { }

                if (!burstDone)
                {
                    burstDone = true;
                    Thread.Sleep(250);
                }
                else
                {
                    Thread.Sleep(PingIntervalMs);
                }
            }
        }

        public static Task<bool> SendInviteAsync(NearbyPeer peer, ConnectionPayload payload, TransferManifest manifest)
        {
            return Task.Run(() =>
            {
                try
                {
                    var env = new Dictionary<string, object>
                    {
                        ["payload"] = payload.ToDict()
                    };
                    if (manifest != null) env["manifest"] = manifest.ToDict();
                    byte[] body = Encoding.UTF8.GetBytes(JsonUtil.Serialize(env));

                    var req = (HttpWebRequest)WebRequest.Create("https://" + peer.Ip + ":" + peer.InvitePort + "/invite");
                    req.Method = "POST";
                    req.ContentType = "application/json; charset=utf-8";
                    req.ContentLength = body.Length;
                    req.Timeout = 4000;
                    req.ReadWriteTimeout = 4000;
                    req.ServerCertificateValidationCallback = TlsHelper.CreatePinnedValidator(peer.Fingerprint);
                    using (var s = req.GetRequestStream())
                    {
                        s.Write(body, 0, body.Length);
                    }
                    using (var resp = (HttpWebResponse)req.GetResponse())
                    {
                        return (int)resp.StatusCode >= 200 && (int)resp.StatusCode < 300;
                    }
                }
                catch
                {
                    return false;
                }
            });
        }

        public static Task SendCancelAsync(NearbyPeer peer, string token)
        {
            return Task.Run(() =>
            {
                try
                {
                    byte[] body = Encoding.UTF8.GetBytes(JsonUtil.Serialize(new Dictionary<string, object> { ["token"] = token }));
                    var req = (HttpWebRequest)WebRequest.Create("https://" + peer.Ip + ":" + peer.InvitePort + "/cancel");
                    req.Method = "POST";
                    req.ContentType = "application/json; charset=utf-8";
                    req.ContentLength = body.Length;
                    req.Timeout = 3000;
                    req.ServerCertificateValidationCallback = TlsHelper.CreatePinnedValidator(peer.Fingerprint);
                    using (var s = req.GetRequestStream()) s.Write(body, 0, body.Length);
                    using (var resp = req.GetResponse()) { }
                }
                catch { }
            });
        }
    }

    /// <summary>
    /// High-throughput HTTP/1.1 Keep-Alive streaming server (256 KB buffer, 512 KB TCP window).
    /// </summary>
    public sealed class FileTransferServer : IDisposable
    {
        private const int CopyBufferSize = 256 * 1024;
        private const int SocketBufferSize = 512 * 1024;

        private readonly int _port;
        private readonly string _token;
        private readonly string _deviceName;
        private readonly List<SelectedFile> _files;
        private readonly Dictionary<string, SelectedFile> _fileMap;
        private readonly long _totalBytes;
        private readonly Action<TransferProgress> _onProgress;
        private readonly Action _onCompleted;
        private readonly Action _onAborted;

        private TcpListener _listener;
        private volatile bool _running;
        private long _totalSentBytes;
        private long _lastEmitMs;
        private Stopwatch _stopwatch;

        public FileTransferServer(
            int port,
            string token,
            string deviceName,
            List<SelectedFile> files,
            Action<TransferProgress> onProgress,
            Action onCompleted,
            Action onAborted)
        {
            _port = port;
            _token = token;
            _deviceName = deviceName;
            _files = files;
            _fileMap = files.ToDictionary(f => f.Id, f => f);
            _totalBytes = files.Sum(f => Math.Max(0L, f.Size));
            _onProgress = onProgress;
            _onCompleted = onCompleted;
            _onAborted = onAborted;
        }

        public void Start()
        {
            if (_running) return;
            _running = true;
            _listener = new TcpListener(IPAddress.Any, _port);
            _listener.Server.ReceiveBufferSize = SocketBufferSize;
            _listener.Start();

            Task.Run(() =>
            {
                while (_running)
                {
                    TcpClient client = null;
                    try
                    {
                        client = _listener.AcceptTcpClient();
                    }
                    catch
                    {
                        if (!_running) break;
                        continue;
                    }
                    Task.Run(() => HandleClient(client));
                }
            });
        }

        public void ResetProgress()
        {
            Interlocked.Exchange(ref _totalSentBytes, 0L);
            Interlocked.Exchange(ref _lastEmitMs, 0L);
            _stopwatch = null;
        }

        public void Stop()
        {
            _running = false;
            try { _listener?.Stop(); } catch { }
        }

        public void Dispose()
        {
            Stop();
        }

        private void HandleClient(TcpClient client)
        {
            using (client)
            {
                try
                {
                    client.NoDelay = true;
                    client.SendBufferSize = SocketBufferSize;
                    client.ReceiveBufferSize = SocketBufferSize;
                    client.ReceiveTimeout = 30_000;
                    client.SendTimeout = 30_000;

                    using (var sslStream = TlsHelper.WrapServerStream(client.GetStream()))
                    {
                        var inBuf = new BufferedStream(sslStream, 8192);
                        var outBuf = new BufferedStream(sslStream, CopyBufferSize);

                        while (_running && client.Connected)
                        {
                            string requestLine = HttpStreamUtil.ReadAsciiLine(inBuf);
                            if (requestLine == null) break;
                            if (requestLine.Length == 0) continue;

                            bool closeConn = false;
                            while (true)
                            {
                                string header = HttpStreamUtil.ReadAsciiLine(inBuf);
                                if (string.IsNullOrEmpty(header)) break;
                                if (header.Equals("Connection: close", StringComparison.OrdinalIgnoreCase))
                                    closeConn = true;
                            }

                            string[] parts = requestLine.Split(' ');
                            if (parts.Length < 2) break;
                            string method = parts[0];
                            string target = parts[1];

                            int qIdx = target.IndexOf('?');
                            string path = qIdx >= 0 ? target.Substring(0, qIdx) : target;
                            string query = qIdx >= 0 ? target.Substring(qIdx + 1) : "";
                            string reqToken = ParseQueryParam(query, "token");

                            if (reqToken != _token)
                            {
                                WriteSimpleResponse(outBuf, "403 Forbidden", "text/plain", "Invalid token", closeConn);
                                if (closeConn) break;
                                continue;
                            }

                            if (path == "/manifest" && method == "GET")
                            {
                                if (_stopwatch == null)
                                {
                                    _stopwatch = Stopwatch.StartNew();
                                    Interlocked.Exchange(ref _totalSentBytes, 0L);
                                }
                                var manifest = new TransferManifest
                                {
                                    DeviceName = _deviceName,
                                    TotalSize = _totalBytes,
                                    Files = _files.Select(f => new RemoteFileItem
                                    {
                                        Id = f.Id,
                                        Name = f.Name,
                                        Size = f.Size,
                                        MimeType = f.MimeType
                                    }).ToList()
                                };
                                WriteSimpleResponse(outBuf, "200 OK", "application/json", manifest.ToJson(), closeConn);
                            }
                            else if (path.StartsWith("/download/") && method == "GET")
                            {
                                string id = path.Substring("/download/".Length);
                                bool keepAlive = StreamFile(id, outBuf, closeConn);
                                if (!keepAlive) break;
                            }
                            else if (path == "/ack" && method == "POST")
                            {
                                WriteSimpleResponse(outBuf, "200 OK", "text/plain", "OK", closeConn);
                                _onCompleted?.Invoke();
                            }
                            else
                            {
                                WriteSimpleResponse(outBuf, "404 Not Found", "text/plain", "Not Found", closeConn);
                            }

                            if (closeConn) break;
                        }
                    }
                }
                catch { }
            }
        }

        private bool StreamFile(string id, Stream outBuf, bool closeConn)
        {
            SelectedFile file;
            if (!_fileMap.TryGetValue(id, out file) || !File.Exists(file.FullPath))
            {
                WriteSimpleResponse(outBuf, "404 Not Found", "text/plain", "File not found", closeConn);
                return !closeConn;
            }

            if (_stopwatch == null) _stopwatch = Stopwatch.StartNew();
            int fileIdx = _files.FindIndex(f => f.Id == id) + 1;
            bool keepAlive = !closeConn;

            string headers =
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: " + (string.IsNullOrWhiteSpace(file.MimeType) ? "application/octet-stream" : file.MimeType) + "\r\n" +
                "Content-Length: " + file.Size + "\r\n" +
                "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            byte[] headerBytes = Encoding.ASCII.GetBytes(headers);
            outBuf.Write(headerBytes, 0, headerBytes.Length);

            byte[] buffer = new byte[CopyBufferSize];
            try
            {
                using (var fs = new FileStream(file.FullPath, FileMode.Open, FileAccess.Read, FileShare.Read, CopyBufferSize))
                {
                    int read;
                    while ((read = fs.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        outBuf.Write(buffer, 0, read);
                        long sent = Interlocked.Add(ref _totalSentBytes, read);
                        long nowMs = _stopwatch.ElapsedMilliseconds;
                        long prevMs = Interlocked.Read(ref _lastEmitMs);
                        if (nowMs - prevMs >= 100 && Interlocked.CompareExchange(ref _lastEmitMs, nowMs, prevMs) == prevMs)
                        {
                            double sec = Math.Max(0.001, nowMs / 1000.0);
                            _onProgress?.Invoke(new TransferProgress
                            {
                                CurrentFileName = file.Name,
                                CurrentFileIndex = fileIdx,
                                TotalFiles = _files.Count,
                                BytesTransferred = sent,
                                TotalBytes = _totalBytes,
                                BytesPerSecond = (long)(sent / sec)
                            });
                        }
                    }
                }
                outBuf.Flush();
            }
            catch (IOException)
            {
                if (_running) _onAborted?.Invoke();
                return false;
            }
            return keepAlive;
        }

        private static void WriteSimpleResponse(Stream outBuf, string status, string contentType, string body, bool closeConn)
        {
            byte[] bodyBytes = Encoding.UTF8.GetBytes(body);
            string headers =
                "HTTP/1.1 " + status + "\r\n" +
                "Content-Type: " + contentType + "; charset=utf-8\r\n" +
                "Content-Length: " + bodyBytes.Length + "\r\n" +
                "Connection: " + (closeConn ? "close" : "keep-alive") + "\r\n\r\n";
            byte[] headerBytes = Encoding.ASCII.GetBytes(headers);
            outBuf.Write(headerBytes, 0, headerBytes.Length);
            outBuf.Write(bodyBytes, 0, bodyBytes.Length);
            outBuf.Flush();
        }

        private static string ParseQueryParam(string query, string key)
        {
            if (string.IsNullOrEmpty(query)) return null;
            foreach (var pair in query.Split('&'))
            {
                int eq = pair.IndexOf('=');
                if (eq > 0 && pair.Substring(0, eq) == key)
                    return pair.Substring(eq + 1);
            }
            return null;
        }
    }

    /// <summary>
    /// High-speed parallel HTTP file client saving directly into %USERPROFILE%\Downloads\DuckSend.
    /// </summary>
    public static class FileTransferClient
    {
        private const int CopyBufferSize = 256 * 1024;
        private const int MaxParallelFiles = 3;

        static FileTransferClient()
        {
            ServicePointManager.DefaultConnectionLimit = 16;
            ServicePointManager.Expect100Continue = false;
            ServicePointManager.UseNagleAlgorithm = false;
        }

        public static Task<TransferManifest> FetchManifestAsync(ConnectionPayload payload)
        {
            return Task.Run(() =>
            {
                string url = "https://" + payload.Host + ":" + payload.Port + "/manifest?token=" + payload.Token;
                var req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "GET";
                req.Timeout = 5000;
                req.ReadWriteTimeout = 10000;
                req.ServerCertificateValidationCallback = TlsHelper.CreatePinnedValidator(payload.Fingerprint);
                using (var resp = (HttpWebResponse)req.GetResponse())
                using (var reader = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    return TransferManifest.FromJson(reader.ReadToEnd());
                }
            });
        }

        public static async Task<List<string>> DownloadAllFilesAsync(
            ConnectionPayload payload,
            TransferManifest manifest,
            Action<TransferProgress> onProgress,
            CancellationToken ct)
        {
            string targetDir = NetworkHelper.GetDownloadsFolder();
            long totalBytes = Math.Max(1L, manifest.TotalSize);
            long totalDownloaded = 0L;
            int completedCount = 0;
            long lastEmitMs = 0L;
            var sw = Stopwatch.StartNew();
            var sem = new SemaphoreSlim(MaxParallelFiles);
            var fileLock = new object();

            var tasks = manifest.Files.Select(fileItem => Task.Run(async () =>
            {
                await sem.WaitAsync(ct);
                try
                {
                    ct.ThrowIfCancellationRequested();
                    string url = "https://" + payload.Host + ":" + payload.Port + "/download/" + fileItem.Id + "?token=" + payload.Token;
                    var req = (HttpWebRequest)WebRequest.Create(url);
                    req.Method = "GET";
                    req.Timeout = 10_000;
                    req.ReadWriteTimeout = 60_000;
                    req.ServerCertificateValidationCallback = TlsHelper.CreatePinnedValidator(payload.Fingerprint);

                    string destPath;
                    lock (fileLock)
                    {
                        destPath = ReserveUniqueFile(targetDir, fileItem.Name);
                    }

                    try
                    {
                        using (var resp = (HttpWebResponse)req.GetResponse())
                        using (var input = resp.GetResponseStream())
                        using (var fs = new FileStream(destPath, FileMode.Create, FileAccess.Write, FileShare.None, CopyBufferSize))
                        {
                            byte[] buffer = new byte[CopyBufferSize];
                            int read;
                            while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                            {
                                ct.ThrowIfCancellationRequested();
                                fs.Write(buffer, 0, read);
                                long dl = Interlocked.Add(ref totalDownloaded, read);
                                long nowMs = sw.ElapsedMilliseconds;
                                long prevMs = Interlocked.Read(ref lastEmitMs);
                                if (nowMs - prevMs >= 100 && Interlocked.CompareExchange(ref lastEmitMs, nowMs, prevMs) == prevMs)
                                {
                                    double sec = Math.Max(0.001, nowMs / 1000.0);
                                    onProgress?.Invoke(new TransferProgress
                                    {
                                        CurrentFileName = fileItem.Name,
                                        CurrentFileIndex = Math.Min(manifest.Files.Count, Volatile.Read(ref completedCount) + 1),
                                        TotalFiles = manifest.Files.Count,
                                        BytesTransferred = dl,
                                        TotalBytes = totalBytes,
                                        BytesPerSecond = (long)(dl / sec)
                                    });
                                }
                            }
                            fs.Flush();
                        }
                    }
                    catch
                    {
                        try { if (File.Exists(destPath)) File.Delete(destPath); } catch { }
                        throw;
                    }

                    Interlocked.Increment(ref completedCount);
                    return Path.GetFileName(destPath);
                }
                finally
                {
                    sem.Release();
                }
            }, ct)).ToArray();

            string[] saved = await Task.WhenAll(tasks);

            double totalSec = Math.Max(0.001, sw.ElapsedMilliseconds / 1000.0);
            long finalBytes = Interlocked.Read(ref totalDownloaded);
            onProgress?.Invoke(new TransferProgress
            {
                CurrentFileName = manifest.Files.LastOrDefault()?.Name ?? "",
                CurrentFileIndex = manifest.Files.Count,
                TotalFiles = manifest.Files.Count,
                BytesTransferred = finalBytes,
                TotalBytes = totalBytes,
                BytesPerSecond = (long)(finalBytes / totalSec)
            });

            // Send POST /ack to Sender
            _ = Task.Run(() =>
            {
                try
                {
                    string ackUrl = "https://" + payload.Host + ":" + payload.Port + "/ack?token=" + payload.Token;
                    var ackReq = (HttpWebRequest)WebRequest.Create(ackUrl);
                    ackReq.Method = "POST";
                    ackReq.ContentLength = 0;
                    ackReq.Timeout = 4000;
                    ackReq.ServerCertificateValidationCallback = TlsHelper.CreatePinnedValidator(payload.Fingerprint);
                    using (var r = ackReq.GetResponse()) { }
                }
                catch { }
            });

            return saved.ToList();
        }

        private static string ReserveUniqueFile(string dir, string rawName)
        {
            char[] invalid = Path.GetInvalidFileNameChars();
            var sb = new StringBuilder(rawName ?? "");
            foreach (char c in invalid) sb.Replace(c, '_');
            string safe = sb.ToString().Trim();
            if (string.IsNullOrEmpty(safe)) safe = "file_" + DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

            string candidate = Path.Combine(dir, safe);
            if (!File.Exists(candidate))
            {
                using (File.Create(candidate)) { }
                return candidate;
            }

            string baseName = Path.GetFileNameWithoutExtension(safe);
            string ext = Path.GetExtension(safe);
            int counter = 1;
            while (File.Exists(candidate))
            {
                candidate = Path.Combine(dir, baseName + " (" + counter + ")" + ext);
                counter++;
            }
            using (File.Create(candidate)) { }
            return candidate;
        }
    }

    internal static class HttpStreamUtil
    {
        public static string ReadAsciiLine(Stream input)
        {
            using (var ms = new MemoryStream())
            {
                bool prevCr = false;
                bool any = false;
                while (true)
                {
                    int b = input.ReadByte();
                    if (b == -1)
                        return any ? Encoding.ASCII.GetString(ms.ToArray()) : null;
                    any = true;
                    if (b == '\n')
                    {
                        byte[] arr = ms.ToArray();
                        int len = (prevCr && arr.Length > 0) ? arr.Length - 1 : arr.Length;
                        return Encoding.ASCII.GetString(arr, 0, len);
                    }
                    prevCr = (b == '\r');
                    ms.WriteByte((byte)b);
                }
            }
        }

        public static byte[] ReadExactBytes(Stream input, int length)
        {
            byte[] buf = new byte[length];
            int offset = 0;
            while (offset < length)
            {
                int r = input.Read(buf, offset, length - offset);
                if (r <= 0) return null;
                offset += r;
            }
            return buf;
        }
    }
}
