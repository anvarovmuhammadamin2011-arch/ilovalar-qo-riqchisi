// "MBSI PC V3.exe": the one file to share with other computers.
// A small window that installs the app for every user of this computer under Program Files
// (admin rights, asked once by Windows), adds "MBSI PC" shortcuts and opens it. A school PC
// needs this: students have no rights there, and the SYSTEM agent runs only trusted files. build-windows.ps1 compiles it with the C# compiler
// that ships with Windows and embeds the app folder as app.zip.
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Security.Principal;
using System.Threading;
using System.Windows.Forms;

[assembly: AssemblyTitle("MBSI PC V3")]
[assembly: AssemblyDescription("MBSI PC: telefonlar va kompyuterlarni boshqarish")]
[assembly: AssemblyCompany("MBSI")]
[assembly: AssemblyProduct("MBSI PC")]
[assembly: AssemblyCopyright("MBSI")]
[assembly: AssemblyVersion("3.3.0.0")]
[assembly: AssemblyFileVersion("3.3.0.0")]

static class MbsiInstaller
{
    // The folder and exe keep their first names: the admin data, the SYSTEM agent task and
    // the usage helper all point there, so an update keeps working without new links.
    const string AppFolder = "Curbox for PC";
    const string AppExe = "Curbox for PC.exe";
    const string ShortcutName = "MBSI PC";
    const string OldShortcutName = "Curbox for PC";
    const string AgentTask = "Curbox for PC Agent";

    static Form form;
    static Label status;
    static ProgressBar bar;
    static Button main;
    static Button close;
    static string installedExe;
    // mbsi-link.txt from the admin panel, next to this exe: the computer links itself after the
    // install, so a USB drive sets up a whole classroom with no typing.
    const string LinkFileName = "mbsi-link.txt";
    static string linkFile;
    // Started again by this installer with admin rights after the person said yes.
    const string ElevatedFlag = "--elevated";
    static bool elevated;

    static bool IsAdmin()
    {
        try
        {
            return new WindowsPrincipal(WindowsIdentity.GetCurrent()).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch (Exception)
        {
            return false;
        }
    }

    [STAThread]
    static void Main(string[] args)
    {
        elevated = IsAdmin();
        bool afterYes = elevated && Array.IndexOf(args, ElevatedFlag) >= 0;
        linkFile = FindLinkFile(Path.GetDirectoryName(Application.ExecutablePath));

        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        form = new Form();
        form.Text = "MBSI PC V3";
        form.FormBorderStyle = FormBorderStyle.FixedDialog;
        form.MaximizeBox = false;
        form.StartPosition = FormStartPosition.CenterScreen;
        form.ClientSize = new Size(480, 250);
        form.Font = new Font("Segoe UI", 10f);
        form.BackColor = Color.White;
        try { form.Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch (Exception) { }

        Label title = new Label();
        title.Text = "MBSI PC V3";
        title.Font = new Font("Segoe UI Semibold", 18f);
        title.AutoSize = true;
        title.Location = new Point(24, 20);

        Label about = new Label();
        about.Text = "Telefonlar va kompyuterlarni boshqarish dasturi.\n"
            + "Kompyuterdagi barcha foydalanuvchilar uchun oʻrnatiladi (administrator huquqi bilan).";
        about.AutoSize = false;
        about.Size = new Size(432, 48);
        about.Location = new Point(26, 66);
        about.ForeColor = Color.FromArgb(90, 90, 90);

        bar = new ProgressBar();
        bar.Location = new Point(26, 128);
        bar.Size = new Size(428, 10);
        bar.Visible = false;

        status = new Label();
        status.AutoSize = false;
        status.Size = new Size(428, 44);
        status.Location = new Point(26, 146);

        main = new Button();
        // The person agrees here first; Windows asks for admin rights only after that.
        main.Text = elevated ? "Oʻrnatish" : "Ha, roziman";
        main.Size = new Size(130, 36);
        main.Location = new Point(324, 196);
        main.Click += OnMain;

        close = new Button();
        close.Text = elevated ? "Bekor qilish" : "Yoʻq";
        close.Size = new Size(130, 36);
        close.Location = new Point(184, 196);
        close.Click += delegate { form.Close(); };

        if (linkFile != null)
        {
            about.Text = "Ulash fayli topildi (" + Path.GetFileName(linkFile) + ").\n"
                + "Dastur oʻrnatiladi va kompyuter oʻqituvchi paneliga oʻzi ulanadi.";
        }
        if (!elevated)
        {
            status.Text = "MBSI PC ni shu kompyuterga oʻrnatishga rozimisiz?\n"
                + "«Ha» dan keyin Windows ham ruxsat soʻraydi: u yerda ham «Ha» ni bosing.";
        }
        // The person already said yes in the first window: go on without asking again.
        if (afterYes) form.Shown += delegate { OnMain(main, EventArgs.Empty); };

        form.Controls.AddRange(new Control[] { title, about, bar, status, main, close });
        form.AcceptButton = main;
        Application.Run(form);
    }

    /**
     * The newest "mbsi-link*.txt" in the folder, or null. A browser saves a second download
     * as "mbsi-link (1).txt", and that one must link the computer too.
     */
    internal static string FindLinkFile(string folder)
    {
        try
        {
            string newest = null;
            DateTime newestTime = DateTime.MinValue;
            foreach (string file in Directory.GetFiles(folder, "mbsi-link*.txt"))
            {
                DateTime time = File.GetLastWriteTimeUtc(file);
                if (newest == null || time > newestTime)
                {
                    newest = file;
                    newestTime = time;
                }
            }
            return newest;
        }
        catch (Exception)
        {
            return null;
        }
    }

    static void OnMain(object sender, EventArgs e)
    {
        if (installedExe != null)
        {
            Open(installedExe);
            form.Close();
            return;
        }
        if (!elevated)
        {
            AskWindows();
            return;
        }
        main.Enabled = false;
        close.Enabled = false;
        bar.Visible = true;
        status.ForeColor = Color.Black;
        status.Text = "Oʻrnatilmoqda...";
        Thread worker = new Thread(Install);
        worker.IsBackground = true;
        worker.Start();
    }

    /** After "Ha, roziman": the same installer again with admin rights; Windows asks now. */
    static void AskWindows()
    {
        try
        {
            ProcessStartInfo info = new ProcessStartInfo(Application.ExecutablePath, ElevatedFlag);
            info.UseShellExecute = true;
            info.Verb = "runas";
            info.WorkingDirectory = Path.GetDirectoryName(Application.ExecutablePath);
            Process.Start(info);
            form.Close();
        }
        catch (Win32Exception ex)
        {
            status.ForeColor = Color.FromArgb(180, 30, 30);
            status.Text = ex.NativeErrorCode == 1223
                ? "Windows ruxsati berilmadi. Oʻrnatish uchun yana «Ha, roziman» ni bosing\nva Windows soʻraganda «Ha» ni tanlang."
                : "Windows ruxsatini soʻrab boʻlmadi: " + ex.Message;
        }
    }

    static void Install()
    {
        string programs = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
        // Versions before 3.1 installed for one user only; that copy is replaced by this one.
        string userCopy = Path.Combine(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs"), AppFolder);
        string target = Path.Combine(programs, AppFolder);
        string staging = Path.Combine(programs, AppFolder + ".new");
        string old = Path.Combine(programs, AppFolder + ".old");
        try
        {
            Directory.CreateDirectory(programs);
            DeleteQuietly(staging);
            DeleteQuietly(old);
            Extract(staging);

            // The agent runs the installed files; it starts again below.
            RunQuietly("schtasks", "/End /TN \"" + AgentTask + "\"");
            // A linked computer's agent locks its folders against deleting (from 3.3); the
            // agent locks them again when it starts.
            string agentData = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), AppFolder);
            foreach (string locked in new string[] { target, agentData })
            {
                if (Directory.Exists(locked)) RunQuietly("icacls", "\"" + locked + "\" /remove:d *S-1-5-4 /C /Q");
            }
            StopRunningCopies(target);
            StopRunningCopies(userCopy);
            bool inPlace = false;
            if (Directory.Exists(target) && !TryMove(target, old))
            {
                // Another program started in this folder holds it (not its files): the folder
                // stays, and only what is inside it is replaced.
                if (!ClearFolder(target))
                {
                    DeleteQuietly(staging);
                    Fail("MBSI PC hozir ishlayapti va uni yopib boʻlmadi.\n"
                        + "Kompyuterni qayta yoqing, keyin yana urinib koʻring.");
                    return;
                }
                inPlace = true;
            }
            string staged = Path.Combine(staging, AppFolder);
            if (inPlace)
            {
                foreach (string dir in Directory.GetDirectories(staged))
                    Directory.Move(dir, Path.Combine(target, Path.GetFileName(dir)));
                foreach (string file in Directory.GetFiles(staged))
                    File.Move(file, Path.Combine(target, Path.GetFileName(file)));
            }
            else
            {
                Directory.Move(staged, target);
            }
            DeleteQuietly(staging);
            DeleteQuietly(old);

            string exe = Path.Combine(target, AppExe);
            DeleteQuietly(userCopy);
            RemoveUserShortcuts();
            MakeShortcuts(exe, target);
            // A linked computer's agent task pointed at the old place: register it again here.
            RunQuietly(exe, "--reinstall-agent");
            if (linkFile != null)
            {
                Status("Kompyuter oʻqituvchi paneliga ulanmoqda...");
                int code = RunQuietly(exe, "--link-file \"" + linkFile + "\"");
                if (code != 0)
                {
                    Fail(LinkProblem(code));
                    return;
                }
                Done(exe, "Tayyor! Kompyuter (" + Environment.MachineName + ") ulandi va himoya yoqildi.\n"
                    + "U oʻqituvchi panelida koʻrinadi. Bu oynani yopishingiz mumkin.");
                return;
            }
            Done(exe, "Tayyor! Barcha foydalanuvchilarning ish stolida \"MBSI PC\" yorligʻi paydo boʻldi.");
        }
        catch (Exception ex)
        {
            DeleteQuietly(staging);
            if (!Directory.Exists(target) && Directory.Exists(old)) TryMove(old, target);
            Fail("Oʻrnatib boʻlmadi: " + ex.Message);
        }
    }

    static void Extract(string staging)
    {
        string root = Path.GetFullPath(staging) + Path.DirectorySeparatorChar;
        using (Stream zipStream = Assembly.GetExecutingAssembly().GetManifestResourceStream("app.zip"))
        using (ZipArchive zip = new ZipArchive(zipStream, ZipArchiveMode.Read))
        {
            int total = zip.Entries.Count;
            int done = 0;
            foreach (ZipArchiveEntry entry in zip.Entries)
            {
                string path = Path.GetFullPath(Path.Combine(staging, entry.FullName.Replace('/', Path.DirectorySeparatorChar)));
                if (!path.StartsWith(root, StringComparison.OrdinalIgnoreCase)) throw new IOException("Bad file in package: " + entry.FullName);
                if (entry.FullName.EndsWith("/") || entry.FullName.EndsWith("\\"))
                {
                    Directory.CreateDirectory(path);
                }
                else
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(path));
                    entry.ExtractToFile(path, true);
                }
                done++;
                if (done % 20 == 0 || done == total) Progress(done * 100 / total);
            }
        }
    }

    /** A running copy locks its files: every user's helper, the admin page, the agent. */
    static void StopRunningCopies(string target)
    {
        string prefix = Path.GetFullPath(target) + Path.DirectorySeparatorChar;
        foreach (Process p in Process.GetProcessesByName(Path.GetFileNameWithoutExtension(AppExe)))
        {
            try
            {
                string file = null;
                // Another user's process may not show its path; with this exe name it is ours.
                try { file = p.MainModule.FileName; } catch (Exception) { }
                if (file == null || file.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                {
                    p.Kill();
                    p.WaitForExit(5000);
                }
            }
            catch (Exception) { }
        }
    }

    static bool TryMove(string from, string to)
    {
        for (int i = 0; i < 10; i++)
        {
            try
            {
                Directory.Move(from, to);
                return true;
            }
            catch (IOException) { Thread.Sleep(500); }
            catch (UnauthorizedAccessException) { Thread.Sleep(500); }
        }
        return false;
    }

    /** Empties a folder that cannot be moved; false when a file in it is still in use. */
    static bool ClearFolder(string dir)
    {
        for (int i = 0; i < 10; i++)
        {
            try
            {
                foreach (string file in Directory.GetFiles(dir, "*", SearchOption.AllDirectories))
                    File.SetAttributes(file, FileAttributes.Normal);
                foreach (string sub in Directory.GetDirectories(dir)) Directory.Delete(sub, true);
                foreach (string file in Directory.GetFiles(dir)) File.Delete(file);
                return true;
            }
            catch (IOException) { Thread.Sleep(500); }
            catch (UnauthorizedAccessException) { Thread.Sleep(500); }
        }
        return false;
    }

    static void DeleteQuietly(string dir)
    {
        try
        {
            if (!Directory.Exists(dir)) return;
            // Earlier installs left some files read only, which Directory.Delete refuses.
            foreach (string file in Directory.GetFiles(dir, "*", SearchOption.AllDirectories))
                File.SetAttributes(file, FileAttributes.Normal);
            Directory.Delete(dir, true);
        }
        catch (Exception) { }
    }

    static int RunQuietly(string file, string arguments)
    {
        try
        {
            ProcessStartInfo info = new ProcessStartInfo(file, arguments);
            info.UseShellExecute = false;
            info.CreateNoWindow = true;
            using (Process p = Process.Start(info))
            {
                if (!p.WaitForExit(120000)) return -1;
                return p.ExitCode;
            }
        }
        catch (Exception) { return -1; }
    }

    /** Shortcuts the per-user versions left for the admin who installed them. */
    static void RemoveUserShortcuts()
    {
        string[] places = {
            Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
            Environment.GetFolderPath(Environment.SpecialFolder.Programs)
        };
        foreach (string place in places)
        {
            foreach (string name in new string[] { ShortcutName, OldShortcutName })
            {
                try { File.Delete(Path.Combine(place, name + ".lnk")); } catch (Exception) { }
            }
        }
    }

    static void MakeShortcuts(string exe, string workDir)
    {
        // For every user of this computer.
        string[] places = {
            Environment.GetFolderPath(Environment.SpecialFolder.CommonDesktopDirectory),
            Environment.GetFolderPath(Environment.SpecialFolder.CommonPrograms)
        };
        foreach (string place in places)
        {
            try { File.Delete(Path.Combine(place, OldShortcutName + ".lnk")); } catch (Exception) { }
            SaveShortcut(Path.Combine(place, ShortcutName + ".lnk"), exe, workDir);
        }
        // Some PCs refuse the shared desktop (a security tool, a redirected folder): then the
        // icon goes on the installing person's own desktop, so there is always one to click.
        string shared = Path.Combine(places[0], ShortcutName + ".lnk");
        if (!File.Exists(shared))
        {
            string own = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), ShortcutName + ".lnk");
            SaveShortcut(own, exe, workDir);
        }
    }

    static bool SaveShortcut(string file, string exe, string workDir)
    {
        try
        {
            Type shellType = Type.GetTypeFromProgID("WScript.Shell");
            object shell = Activator.CreateInstance(shellType);
            object link = shellType.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shell, new object[] { file });
            Type linkType = link.GetType();
            linkType.InvokeMember("TargetPath", BindingFlags.SetProperty, null, link, new object[] { exe });
            linkType.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, link, new object[] { workDir });
            linkType.InvokeMember("IconLocation", BindingFlags.SetProperty, null, link, new object[] { exe + ",0" });
            linkType.InvokeMember("Description", BindingFlags.SetProperty, null, link, new object[] { "MBSI PC: telefonlar va kompyuterlarni boshqarish" });
            linkType.InvokeMember("Save", BindingFlags.InvokeMethod, null, link, null);
            return File.Exists(file);
        }
        catch (Exception)
        {
            return false;
        }
    }

    static void Open(string exe)
    {
        try
        {
            ProcessStartInfo info = new ProcessStartInfo(exe);
            info.WorkingDirectory = Path.GetDirectoryName(exe);
            Process.Start(info);
        }
        catch (Exception ex)
        {
            MessageBox.Show(form, "Ochib boʻlmadi: " + ex.Message, "MBSI PC V3");
        }
    }

    static void Progress(int percent)
    {
        form.BeginInvoke((MethodInvoker)delegate { bar.Value = Math.Min(100, percent); });
    }

    /** The exit codes of "--link-file" (PcUser.LINK_*), as the teacher should read them. */
    static string LinkProblem(int code)
    {
        switch (code)
        {
            case 3:
                return "Dastur oʻrnatildi, lekin ulash kaliti notoʻgʻri yoki muddati oʻtgan.\n"
                    + "Admin paneldan yangi " + LinkFileName + " yuklab oling va qayta urinib koʻring.";
            case 4:
                return "Dastur oʻrnatildi, lekin serverga ulanib boʻlmadi.\n"
                    + "Internetni tekshiring va \"Qayta urinish\" ni bosing.";
            case 5:
                return "Dastur oʻrnatildi, lekin himoyani yoqib boʻlmadi.\n"
                    + "Kompyuterni qayta yoqib, yana urinib koʻring.";
            default:
                return "Dastur oʻrnatildi, lekin " + LinkFileName + " ni oʻqib boʻlmadi (kod " + code + ").\n"
                    + "Faylni admin paneldan qayta yuklab oling.";
        }
    }

    static void Status(string text)
    {
        form.BeginInvoke((MethodInvoker)delegate { status.Text = text; });
    }

    static void Done(string exe, string message)
    {
        form.BeginInvoke((MethodInvoker)delegate
        {
            installedExe = exe;
            bar.Value = 100;
            status.ForeColor = Color.FromArgb(0, 120, 60);
            status.Text = message;
            main.Text = "Ochish";
            main.Enabled = true;
            close.Text = "Yopish";
            close.Enabled = true;
            main.Focus();
        });
    }

    static void Fail(string message)
    {
        form.BeginInvoke((MethodInvoker)delegate
        {
            bar.Visible = false;
            status.ForeColor = Color.FromArgb(180, 30, 30);
            status.Text = message;
            main.Text = "Qayta urinish";
            main.Enabled = true;
            close.Text = "Yopish";
            close.Enabled = true;
        });
    }
}
