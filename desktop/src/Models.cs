using System;
using System.Collections.Generic;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace DuckSend
{
    public enum TransferMode
    {
        LAN,
        HOTSPOT
    }

    public sealed class ConnectionPayload
    {
        public int Version = 1;
        public TransferMode Mode = TransferMode.LAN;
        public string Host = "";
        public int Port;
        public string Token = "";
        public string DeviceName = "Windows PC";
        public int FileCount;
        public long TotalSize;
        public string Ssid;
        public string Password;
        public bool Wpa3;
        public bool Tls = true;
        public string Fingerprint;

        public Dictionary<string, object> ToDict()
        {
            var d = new Dictionary<string, object>
            {
                ["v"] = Version,
                ["m"] = Mode.ToString(),
                ["h"] = Host,
                ["p"] = Port,
                ["t"] = Token,
                ["d"] = DeviceName,
                ["c"] = FileCount,
                ["s"] = TotalSize
            };
            if (!string.IsNullOrEmpty(Ssid)) d["ssid"] = Ssid;
            if (!string.IsNullOrEmpty(Password)) d["pass"] = Password;
            if (Wpa3) d["w3"] = true;
            if (Tls) d["tls"] = true;
            if (!string.IsNullOrEmpty(Fingerprint)) d["fp"] = Fingerprint;
            return d;
        }

        public string ToJson()
        {
            return JsonUtil.Serialize(ToDict());
        }

        public static ConnectionPayload FromDict(IDictionary<string, object> obj)
        {
            if (obj == null) return null;
            if (!obj.ContainsKey("h") || !obj.ContainsKey("p") || !obj.ContainsKey("t"))
                return null;

            string modeStr = JsonUtil.GetString(obj, "m", "LAN");
            TransferMode mode = TransferMode.LAN;
            Enum.TryParse(modeStr, true, out mode);

            return new ConnectionPayload
            {
                Version = JsonUtil.GetInt(obj, "v", 1),
                Mode = mode,
                Host = JsonUtil.GetString(obj, "h", ""),
                Port = JsonUtil.GetInt(obj, "p", 0),
                Token = JsonUtil.GetString(obj, "t", ""),
                DeviceName = JsonUtil.GetString(obj, "d", "Device"),
                FileCount = JsonUtil.GetInt(obj, "c", 1),
                TotalSize = JsonUtil.GetLong(obj, "s", 0L),
                Ssid = JsonUtil.GetString(obj, "ssid", null),
                Password = JsonUtil.GetString(obj, "pass", null),
                Wpa3 = JsonUtil.GetBool(obj, "w3", false),
                Tls = JsonUtil.GetBool(obj, "tls", true),
                Fingerprint = JsonUtil.GetString(obj, "fp", null)
            };
        }

        public static ConnectionPayload FromJson(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return null;
            try
            {
                var obj = JsonUtil.DeserializeObject(raw.Trim());
                return FromDict(obj);
            }
            catch
            {
                return null;
            }
        }
    }

    public sealed class SelectedFile
    {
        public string Id;
        public string FullPath;
        public string Name;
        public long Size;
        public string MimeType;
    }

    public sealed class RemoteFileItem
    {
        public string Id;
        public string Name;
        public long Size;
        public string MimeType;
    }

    public sealed class TransferManifest
    {
        public string DeviceName = "Windows PC";
        public long TotalSize;
        public List<RemoteFileItem> Files = new List<RemoteFileItem>();

        public Dictionary<string, object> ToDict()
        {
            var list = new List<Dictionary<string, object>>();
            foreach (var f in Files)
            {
                list.Add(new Dictionary<string, object>
                {
                    ["id"] = f.Id,
                    ["name"] = f.Name,
                    ["size"] = f.Size,
                    ["mimeType"] = f.MimeType ?? "application/octet-stream"
                });
            }
            return new Dictionary<string, object>
            {
                ["deviceName"] = DeviceName,
                ["totalSize"] = TotalSize,
                ["files"] = list
            };
        }

        public string ToJson()
        {
            return JsonUtil.Serialize(ToDict());
        }

        public static TransferManifest FromDict(IDictionary<string, object> obj)
        {
            if (obj == null || !obj.ContainsKey("files")) return null;
            var manifest = new TransferManifest
            {
                DeviceName = JsonUtil.GetString(obj, "deviceName", "Device")
            };

            var rawFiles = obj["files"] as System.Collections.IEnumerable;
            long computedTotal = 0;
            if (rawFiles != null)
            {
                foreach (var item in rawFiles)
                {
                    var fd = item as IDictionary<string, object>;
                    if (fd == null) continue;
                    long sz = JsonUtil.GetLong(fd, "size", 0L);
                    computedTotal += sz;
                    manifest.Files.Add(new RemoteFileItem
                    {
                        Id = JsonUtil.GetString(fd, "id", ""),
                        Name = JsonUtil.GetString(fd, "name", "file"),
                        Size = sz,
                        MimeType = JsonUtil.GetString(fd, "mimeType", "application/octet-stream")
                    });
                }
            }
            manifest.TotalSize = JsonUtil.GetLong(obj, "totalSize", computedTotal);
            return manifest;
        }

        public static TransferManifest FromJson(string raw)
        {
            var obj = JsonUtil.DeserializeObject(raw);
            var m = FromDict(obj);
            if (m == null) throw new InvalidDataException("Invalid manifest JSON");
            return m;
        }
    }

    public sealed class NearbyPeer
    {
        public string Id;
        public string Alias;
        public string Model;
        public string Ip;
        public int InvitePort;
        public long LastSeenTicks;
        public string Fingerprint;
    }

    public sealed class TransferProgress
    {
        public string CurrentFileName = "";
        public int CurrentFileIndex;
        public int TotalFiles;
        public long BytesTransferred;
        public long TotalBytes;
        public long BytesPerSecond;

        public double Fraction
        {
            get
            {
                if (TotalBytes <= 0) return 0.0;
                double f = (double)BytesTransferred / TotalBytes;
                return f < 0 ? 0 : (f > 1 ? 1 : f);
            }
        }
    }

    public static class FormatUtil
    {
        public static string FormatFileSize(long bytes)
        {
            if (bytes < 1024L) return bytes + " B";
            double kb = bytes / 1024.0;
            if (kb < 1024.0) return kb.ToString("0.0") + " KB";
            double mb = kb / 1024.0;
            if (mb < 1024.0) return mb.ToString("0.0") + " MB";
            double gb = mb / 1024.0;
            return gb.ToString("0.00") + " GB";
        }

        public static string GuessMimeType(string fileName)
        {
            string ext = (Path.GetExtension(fileName) ?? "").ToLowerInvariant();
            switch (ext)
            {
                case ".jpg":
                case ".jpeg": return "image/jpeg";
                case ".png": return "image/png";
                case ".gif": return "image/gif";
                case ".webp": return "image/webp";
                case ".mp4": return "video/mp4";
                case ".mkv": return "video/x-matroska";
                case ".mov": return "video/quicktime";
                case ".mp3": return "audio/mpeg";
                case ".wav": return "audio/wav";
                case ".pdf": return "application/pdf";
                case ".zip": return "application/zip";
                case ".apk": return "application/vnd.android.package-archive";
                case ".txt": return "text/plain";
                default: return "application/octet-stream";
            }
        }
    }

    public static class JsonUtil
    {
        private static JavaScriptSerializer CreateSerializer()
        {
            return new JavaScriptSerializer { MaxJsonLength = 16 * 1024 * 1024 };
        }

        public static string Serialize(object obj)
        {
            return CreateSerializer().Serialize(obj);
        }

        public static IDictionary<string, object> DeserializeObject(string json)
        {
            return CreateSerializer().DeserializeObject(json) as IDictionary<string, object>;
        }

        public static string GetString(IDictionary<string, object> d, string key, string fallback)
        {
            object val;
            if (d != null && d.TryGetValue(key, out val) && val != null)
            {
                string s = val.ToString();
                return s.Length > 0 ? s : fallback;
            }
            return fallback;
        }

        public static int GetInt(IDictionary<string, object> d, string key, int fallback)
        {
            object val;
            if (d != null && d.TryGetValue(key, out val) && val != null)
            {
                int res;
                if (int.TryParse(val.ToString(), out res)) return res;
            }
            return fallback;
        }

        public static long GetLong(IDictionary<string, object> d, string key, long fallback)
        {
            object val;
            if (d != null && d.TryGetValue(key, out val) && val != null)
            {
                long res;
                if (long.TryParse(val.ToString(), out res)) return res;
            }
            return fallback;
        }

        public static bool GetBool(IDictionary<string, object> d, string key, bool fallback)
        {
            object val;
            if (d != null && d.TryGetValue(key, out val) && val != null)
            {
                if (val is bool) return (bool)val;
                bool res;
                if (bool.TryParse(val.ToString(), out res)) return res;
            }
            return fallback;
        }
    }

    public static class DeviceAlias
    {
        private static readonly string[] Aliases = new[]
        {
            "🥭 Golden Mango",
            "🍓 Sweet Berry",
            "🥑 Fresh Avocado",
            "🍉 Crisp Melon",
            "🧋 Boba Tea",
            "🍜 Warm Ramen",
            "🥐 Butter Croissant",
            "🍍 Sunny Pineapple",
            "🍑 Juicy Peach",
            "🍊 Citrus Orange",
            "🥟 Hot Dumpling",
            "🍇 Dark Grape",
            "🥥 Fresh Coconut",
            "🍋 Zesty Lemon",
            "🍒 Red Cherry",
            "🍌 Sweet Banana",
            "🍏 Green Apple",
            "🍐 Honey Pear",
            "🥝 Wild Kiwi",
            "🍰 Shortcake",
            "🍡 Soft Mochi",
            "🍣 Fresh Sushi",
            "🍕 Hot Pizza",
            "🌮 Crispy Taco",
            "🍧 Shaved Ice",
            "🍮 Caramel Flan",
            "🍈 Honeydew",
            "🥨 Warm Pretzel"
        };

        private static string ConfigPath
        {
            get
            {
                string dir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "DuckSend"
                );
                Directory.CreateDirectory(dir);
                return Path.Combine(dir, "device_config.json");
            }
        }

        public static void LoadOrCreate(out string deviceId, out string alias)
        {
            try
            {
                if (File.Exists(ConfigPath))
                {
                    var d = JsonUtil.DeserializeObject(File.ReadAllText(ConfigPath, Encoding.UTF8));
                    string id = JsonUtil.GetString(d, "deviceId", null);
                    string al = JsonUtil.GetString(d, "alias", null);
                    if (!string.IsNullOrWhiteSpace(id) && !string.IsNullOrWhiteSpace(al))
                    {
                        deviceId = id;
                        alias = al;
                        return;
                    }
                }
            }
            catch { }

            string machineSeed = Environment.MachineName + "_" + Environment.UserName;
            deviceId = "pc_" + Guid.NewGuid().ToString("N").Substring(0, 8);
            int idx = Math.Abs(machineSeed.GetHashCode() ^ NextCryptoInt()) % Aliases.Length;
            alias = Aliases[idx];
            Save(deviceId, alias);
        }

        public static string Randomize(string deviceId, string currentAlias)
        {
            var candidates = new List<string>();
            foreach (var a in Aliases)
            {
                if (a != currentAlias) candidates.Add(a);
            }
            string next = candidates[Math.Abs(NextCryptoInt()) % candidates.Count];
            Save(deviceId, next);
            return next;
        }

        private static void Save(string deviceId, string alias)
        {
            try
            {
                var json = JsonUtil.Serialize(new Dictionary<string, object>
                {
                    ["deviceId"] = deviceId,
                    ["alias"] = alias
                });
                File.WriteAllText(ConfigPath, json, Encoding.UTF8);
            }
            catch { }
        }

        private static int NextCryptoInt()
        {
            byte[] b = new byte[4];
            using (var rng = RandomNumberGenerator.Create())
            {
                rng.GetBytes(b);
            }
            return BitConverter.ToInt32(b, 0) & int.MaxValue;
        }
    }
}
