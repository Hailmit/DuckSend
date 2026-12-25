using System;
using System.Reflection;
using System.Threading;
using System.Windows;

[assembly: AssemblyTitle("DuckSend")]
[assembly: AssemblyDescription("Minimalist High-Speed LAN File Sharing for Windows & Android")]
[assembly: AssemblyCompany("DuckSend")]
[assembly: AssemblyProduct("DuckSend")]
[assembly: AssemblyVersion("1.0.0.0")]
[assembly: AssemblyFileVersion("1.0.0.0")]

namespace DuckSend
{
    public static class Program
    {
        [STAThread]
        public static void Main(string[] args)
        {
            var app = new Application
            {
                ShutdownMode = ShutdownMode.OnMainWindowClose
            };
            var win = new MainWindow(args);
            app.MainWindow = win;
            app.Run(win);
        }
    }
}
