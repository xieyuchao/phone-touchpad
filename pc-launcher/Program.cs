using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace PhoneTouchpadServer
{
    /// <summary>
    /// 手机万能遥控 · 电脑端服务 (托盘应用)
    /// 起动后自动在后台运行 runtime\python.exe server.py --no-browser，
    /// 手机 App 通过局域网/USB 自动连接；关窗口不退出，右键托盘图标可退出。
    /// </summary>
    static class Program
    {
        static NotifyIcon _tray;
        static Process _py;
        static string _dir;
        static string _logPath;

        [STAThread]
        static void Main()
        {
            // 注意: 自包含单文件发布 (PublishSingleFile) 时 AppDomain.BaseDirectory 指向临时解压目录,
            // 必须用真实 exe 所在目录, 才能找到旁边的 runtime\python.exe / server.py / static。
            try
            {
                var exePath = Process.GetCurrentProcess().MainModule.FileName;
                _dir = Path.GetDirectoryName(exePath);
                if (!string.IsNullOrEmpty(_dir) &&
                    !_dir.EndsWith(Path.DirectorySeparatorChar.ToString()))
                    _dir += Path.DirectorySeparatorChar;
            }
            catch { _dir = null; }
            if (string.IsNullOrEmpty(_dir)) _dir = AppDomain.CurrentDomain.BaseDirectory;
            _logPath = Path.Combine(_dir, "server.log");

            // 单实例: 已在运行则直接退出 (再次双击不会有第二个服务)
            bool created;
            using (var mutex = new Mutex(true, "PhoneTouchpadServer_SingleInstance", out created))
            {
                if (!created) return;
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                StartServer();
                BuildTray();
                Application.Run();
                StopServer();
            }
        }

        static bool PortAlive(int port)
        {
            try
            {
                using (var c = new TcpClient())
                {
                    var ar = c.BeginConnect("127.0.0.1", port, null, null);
                    if (!ar.AsyncWaitHandle.WaitOne(300)) return false;
                    c.EndConnect(ar);
                    return true;
                }
            }
            catch { return false; }
        }

        static void StartServer()
        {
            string py = Path.Combine(_dir, "runtime", "python.exe");
            string script = Path.Combine(_dir, "server.py");
            if (!File.Exists(py) || !File.Exists(script))
            {
                MessageBox.Show("缺少 runtime\\python.exe 或 server.py，请重新安装 PhoneTouchpadServer。",
                    "手机万能遥控", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return;
            }
            if (PortAlive(8765)) return; // 已有外部 server.py 在跑

            try
            {
                var psi = new ProcessStartInfo
                {
                    FileName = py,
                    Arguments = "-u -X utf8 server.py --no-browser",
                    WorkingDirectory = _dir,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                };
                psi.EnvironmentVariables["PYTHONIOENCODING"] = "utf-8";
                _py = new Process { StartInfo = psi, EnableRaisingEvents = true };
                var logLock = new object();
                Action<string> write = line =>
                {
                    if (line == null) return;
                    try
                    {
                        lock (logLock)
                        {
                            var fi = new FileInfo(_logPath);
                            if (fi.Exists && fi.Length > 512 * 1024) fi.Delete();
                            File.AppendAllText(_logPath,
                                DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss ") + line + Environment.NewLine, Encoding.UTF8);
                        }
                    }
                    catch { }
                };
                _py.OutputDataReceived += (s, e) => write(e.Data);
                _py.ErrorDataReceived += (s, e) => write("[err] " + e.Data);
                _py.Start();
                _py.BeginOutputReadLine();
                _py.BeginErrorReadLine();
            }
            catch (Exception ex)
            {
                MessageBox.Show("启动服务失败: " + ex.Message, "手机万能遥控",
                    MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        static void StopServer()
        {
            try { if (_py != null && !_py.HasExited) _py.Kill(); } catch { }
        }

        static void BuildTray()
        {
            var menu = new ContextMenuStrip();
            menu.Items.Add("打开连接页 (配对码/扫码)", null, (s, e) =>
            {
                try { Process.Start(new ProcessStartInfo("http://127.0.0.1:8765/connect") { UseShellExecute = true }); } catch { }
            });
            menu.Items.Add("打开日志 server.log", null, (s, e) =>
            {
                try { Process.Start(new ProcessStartInfo(_logPath) { UseShellExecute = true }); } catch { }
            });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("重启动服务", null, (s, e) =>
            {
                StopServer();
                Thread.Sleep(400);
                StartServer();
            });
            menu.Items.Add("退出 (手机将断开)", null, (s, e) =>
            {
                _tray.Visible = false;
                Application.Exit();
            });

            _tray = new NotifyIcon
            {
                Icon = SystemIcons.Application,
                Text = "手机万能遥控 · 电脑服务运行中 (端口 8765)",
                ContextMenuStrip = menu,
                Visible = true,
            };
            _tray.DoubleClick += (s, e) =>
            {
                try { Process.Start(new ProcessStartInfo("http://127.0.0.1:8765/connect") { UseShellExecute = true }); } catch { }
            };
            _tray.BalloonTipTitle = "手机万能遥控";
            _tray.BalloonTipText = _py != null ? "电脑端服务已启动，手机打开 App 会自动连接。" : "检测到已有服务在运行。";
            _tray.ShowBalloonTip(2500);
        }
    }
}
