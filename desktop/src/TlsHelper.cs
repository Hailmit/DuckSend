using System;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace DuckSend
{
    /// <summary>
    /// Zero-dependency Self-Signed X.509 RSA-2048 TLS 1.2 helper for Windows (.NET Framework 4.8).
    /// Wire-compatible with Android TlsHelper (Base64Url SHA-256 certificate fingerprint pinning).
    /// </summary>
    public static class TlsHelper
    {
        private sealed class Identity
        {
            public X509Certificate2 Certificate;
            public string Fingerprint;
        }

        private static readonly Lazy<Identity> _identity = new Lazy<Identity>(GenerateIdentity);

        static TlsHelper()
        {
            // Enforce TLS 1.2 (and TLS 1.3 if supported by Windows 11) globally for HttpWebRequest
            try
            {
                ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12 | (SecurityProtocolType)12288;
            }
            catch
            {
                ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            }
        }

        public static X509Certificate2 Certificate => _identity.Value.Certificate;

        /// <summary>Base64Url (no padding) SHA-256 fingerprint of this PC's ephemeral TLS certificate.</summary>
        public static string Fingerprint => _identity.Value.Fingerprint;

        public static SslStream WrapServerStream(NetworkStream netStream)
        {
            var ssl = new SslStream(netStream, leaveInnerStreamOpen: false);
            ssl.AuthenticateAsServer(
                Certificate,
                clientCertificateRequired: false,
                enabledSslProtocols: SslProtocols.Tls12,
                checkCertificateRevocation: false);
            return ssl;
        }

        /// <summary>
        /// Per-request certificate validator that strictly checks SHA-256 fingerprint when provided.
        /// </summary>
        public static RemoteCertificateValidationCallback CreatePinnedValidator(string expectedFingerprint)
        {
            return (sender, cert, chain, sslErrors) =>
            {
                if (cert == null) return false;
                if (string.IsNullOrWhiteSpace(expectedFingerprint))
                {
                    // Manual Connect by IP: channel is still TLS-encrypted; auth enforced by session code
                    return true;
                }
                string actual = Sha256Base64Url(cert.GetRawCertData());
                return FixedTimeEquals(actual, expectedFingerprint);
            };
        }

        public static string Sha256Base64Url(byte[] data)
        {
            using (var sha = SHA256.Create())
            {
                byte[] hash = sha.ComputeHash(data);
                return Convert.ToBase64String(hash)
                    .TrimEnd('=')
                    .Replace('+', '-')
                    .Replace('/', '_');
            }
        }

        private static bool FixedTimeEquals(string a, string b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
            return diff == 0;
        }

        private static Identity GenerateIdentity()
        {
            using (var rsa = RSA.Create(2048))
            {
                var req = new CertificateRequest(
                    "CN=DuckSend",
                    rsa,
                    HashAlgorithmName.SHA256,
                    RSASignaturePadding.Pkcs1);
                using (var raw = req.CreateSelfSigned(
                    DateTimeOffset.UtcNow.AddDays(-1),
                    DateTimeOffset.UtcNow.AddDays(365)))
                {
                    // Re-import via PFX so Windows Schannel can access the private key reliably
                    string pwd = Guid.NewGuid().ToString("N");
                    byte[] pfx = raw.Export(X509ContentType.Pfx, pwd);
                    var cert = new X509Certificate2(
                        pfx,
                        pwd,
                        X509KeyStorageFlags.Exportable | X509KeyStorageFlags.UserKeySet);

                    return new Identity
                    {
                        Certificate = cert,
                        Fingerprint = Sha256Base64Url(cert.RawData)
                    };
                }
            }
        }
    }
}
