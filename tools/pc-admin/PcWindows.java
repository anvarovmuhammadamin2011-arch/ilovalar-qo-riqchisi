import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Windows parts of the computer agent: Task Scheduler, the hosts file, Start menu programs. */
final class PcWindows implements PcOs {

    static final PcWindows INSTANCE = new PcWindows();

    static final String TASK_NAME = "Curbox for PC Agent";
    static final String RUN_KEY = "HKLM:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    static final String RUN_VALUE = "Curbox for PC usage";
    static final String HELPER_TASK = "MBSI Helper";
    static final String SID_SYSTEM = "*S-1-5-18";
    static final String SID_ADMINS = "*S-1-5-32-544";
    static final String SID_USERS = "*S-1-5-32-545";
    /** Everyone signed in at the keyboard; tasks running as SYSTEM are not in it. */
    static final String SID_INTERACTIVE = "*S-1-5-4";
    static final String UNINSTALL_KEY_REG = "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\MBSI PC";
    static final String REMOVE_TASK = "MBSI Remove";

    /** Never closed, even when an admin blocks them: Windows needs them, or Curbox does. */
    static final Set<String> ESSENTIAL = Set.of(
        "system", "registry", "smss.exe", "csrss.exe", "wininit.exe", "winlogon.exe", "services.exe",
        "lsass.exe", "svchost.exe", "dwm.exe", "explorer.exe", "sihost.exe", "taskhostw.exe", "ctfmon.exe",
        "fontdrvhost.exe", "runtimebroker.exe", "searchhost.exe", "searchapp.exe",
        "startmenuexperiencehost.exe", "shellexperiencehost.exe", "textinputhost.exe", "lockapp.exe",
        "logonui.exe", "conhost.exe", "taskmgr.exe", "curbox for pc.exe", "java.exe", "javaw.exe",
        "powershell.exe", "cmd.exe", "schtasks.exe"
    );

    /**
     * "Reset this PC" (also what Settings > System > Recovery starts) and System Restore: both
     * take MBSI away, a restore because the point is older than MBSI.
     */
    static final Set<String> RESET_PROGRAMS = Set.of("systemreset.exe", "rstrui.exe");

    /**
     * The status words reagentc /info prints, lower case. English on most computers; the
     * Russian ones in case a translated Windows translates them too. Anything else is unknown,
     * and an unknown state is never turned off.
     */
    static final Set<String> RE_ENABLED = Set.of("enabled", "включено", "включен");
    static final Set<String> RE_DISABLED = Set.of("disabled", "отключено", "отключен", "выключено", "выключен");

    /** The lock screen and sign in screen are in front while nobody uses the PC. */
    static final Set<String> TRACK_SKIP = Set.of("lockapp.exe", "logonui.exe", "idle.exe");

    /**
     * Prints "pid|idle ms|process name" every 5 seconds: the program in front and how long
     * since the last key press or mouse move. Plain Windows calls, no extra download.
     */
    static final String TRACKER_SCRIPT = String.join("\n",
        "$ErrorActionPreference = 'Stop'", // a closed pipe (helper gone) ends this loop
        "[Console]::OutputEncoding = [Text.Encoding]::UTF8",
        "Add-Type -TypeDefinition @'",
        "using System;",
        "using System.Runtime.InteropServices;",
        "public static class CurboxFront {",
        "  [StructLayout(LayoutKind.Sequential)] public struct LastInput { public uint Size; public uint Time; }",
        "  [DllImport(\"user32.dll\")] static extern IntPtr GetForegroundWindow();",
        "  [DllImport(\"user32.dll\")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint pid);",
        "  [DllImport(\"user32.dll\")] static extern bool GetLastInputInfo(ref LastInput info);",
        "  public static uint Pid() { uint pid = 0; IntPtr w = GetForegroundWindow(); if (w != IntPtr.Zero) GetWindowThreadProcessId(w, out pid); return pid; }",
        "  public static uint IdleMs() { LastInput i = new LastInput(); i.Size = (uint)Marshal.SizeOf(i); if (!GetLastInputInfo(ref i)) return 0; return unchecked((uint)Environment.TickCount - i.Time); }",
        "}",
        "'@",
        // .NET drops write errors on a closed console pipe, so a killed helper would leave
        // this loop running for good (and holding its folder): it watches the helper instead.
        "$helper = [Diagnostics.Process]::GetProcessById(HELPER_PID)",
        "while (-not $helper.HasExited) {",
        "  $id = [CurboxFront]::Pid(); $name = ''",
        "  if ($id -gt 0) { try { $name = [Diagnostics.Process]::GetProcessById([int]$id).ProcessName } catch { } }",
        "  [Console]::Out.WriteLine(\"$id|$([CurboxFront]::IdleMs())|$name\"); [Console]::Out.Flush()",
        "  Start-Sleep -Seconds 5",
        "}");

    private PcWindows() {
    }

    @Override
    public String platform() {
        return "windows";
    }

    @Override
    public String osVersion() {
        return CurboxAdmin.limit(System.getProperty("os.name", "Windows"), 40);
    }

    @Override
    public String computerName() {
        String name = System.getenv("COMPUTERNAME");
        return name == null || name.trim().isEmpty() ? "Computer" : name.trim();
    }

    @Override
    public Path defaultAgentDir() {
        String programData = System.getenv("ProgramData");
        return programData == null ? CurboxAdmin.DATA_DIR : Paths.get(programData, CurboxAdmin.APP_NAME);
    }

    @Override
    public Path defaultHostsFile() {
        String root = System.getenv("SystemRoot");
        return Paths.get(root == null ? "C:\\Windows" : root, "System32", "drivers", "etc", "hosts");
    }

    @Override
    public String hostsNewline() {
        return "\r\n";
    }

    @Override
    public void flushDns() {
        CurboxAdmin.runQuietly("ipconfig", "/flushdns");
    }

    @Override
    public Set<String> essential() {
        return ESSENTIAL;
    }

    @Override
    public String blockKey(String app) {
        String exe = app.toLowerCase(Locale.ROOT);
        exe = exe.substring(Math.max(exe.lastIndexOf('\\'), exe.lastIndexOf('/')) + 1);
        return exe.endsWith(".exe") ? exe : exe + ".exe";
    }

    /** Folders standard users cannot write to, lower case with a trailing backslash. */
    private static List<String> adminFolders;

    @Override
    public boolean adminInstalled(String path) {
        if (adminFolders == null) {
            List<String> folders = new ArrayList<>();
            for (String env : new String[] {"SystemRoot", "ProgramFiles", "ProgramFiles(x86)", "ProgramW6432"}) {
                String v = System.getenv(env);
                if (v != null && !v.trim().isEmpty()) folders.add(v.trim().toLowerCase(Locale.ROOT).replaceAll("\\\\+$", "") + "\\");
            }
            if (folders.isEmpty()) folders.add("c:\\windows\\");
            adminFolders = folders;
        }
        String p = path.toLowerCase(Locale.ROOT).replace('/', '\\');
        for (String folder : adminFolders) if (p.startsWith(folder)) return true;
        return false;
    }

    @Override
    public String processKey(ProcessHandle process) {
        Optional<String> command = process.info().command();
        if (!command.isPresent()) return null;
        return Paths.get(command.get()).getFileName().toString().toLowerCase(Locale.ROOT);
    }

    /** Programs in every user's Start menu, as [{"p": "telegram.exe", "l": "Telegram"}]. */
    @Override
    public List<Map<String, Object>> scanPrograms(Path workDir) {
        String script = String.join("\n",
            "[Console]::OutputEncoding = [Text.Encoding]::UTF8",
            "$sh = New-Object -ComObject WScript.Shell",
            "$roots = @(Join-Path $env:ProgramData 'Microsoft\\Windows\\Start Menu\\Programs')",
            "Get-ChildItem (Join-Path $env:SystemDrive 'Users') -Directory -ErrorAction SilentlyContinue | ForEach-Object {",
            "  $roots += Join-Path $_.FullName 'AppData\\Roaming\\Microsoft\\Windows\\Start Menu\\Programs' }",
            "Get-ChildItem -Path $roots -Recurse -Filter *.lnk -ErrorAction SilentlyContinue | ForEach-Object {",
            "  try { $t = $sh.CreateShortcut($_.FullName).TargetPath } catch { $t = '' }",
            "  if ($t -and $t.ToLower().EndsWith('.exe')) { $_.BaseName + '|' + [IO.Path]::GetFileName($t) } }");
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        Path out = workDir.resolve("programs.txt");
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded)
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .start();
            if (!p.waitFor(90, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            Map<String, String> byExe = new LinkedHashMap<>();
            for (String line : Files.readAllLines(out, StandardCharsets.UTF_8)) {
                int bar = line.lastIndexOf('|');
                if (bar <= 0) continue;
                String name = line.substring(0, bar).replace("\uFEFF", "").trim();
                String exe = line.substring(bar + 1).trim().toLowerCase(Locale.ROOT);
                if (name.toLowerCase(Locale.ROOT).contains("uninstall") || exe.startsWith("unins")) continue;
                if (exe.isEmpty() || ESSENTIAL.contains(exe)) continue;
                byExe.putIfAbsent(exe, name);
            }
            return PcUser.programList(byExe);
        } catch (Exception e) {
            System.out.println("Program scan failed: " + e);
            return null;
        }
    }

    /** Runs this app again with admin rights. Windows shows its permission prompt; a "No" returns non zero. */
    @Override
    public int runElevated(String exe, String flag, String argument) {
        String script = "$p = Start-Process -FilePath '" + exe.replace("'", "''") + "'"
            + " -ArgumentList '" + flag + "', '\"" + argument.replace("'", "''") + "\"'"
            + " -Verb RunAs -Wait -PassThru; exit $p.ExitCode";
        // Encoded: Java does not escape the quotes inside a -Command argument, so a path with
        // spaces ("Curbox for PC") reached the app cut up and the install failed.
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        return CurboxAdmin.runQuietly("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
    }

    /** Registers the agent as a Windows task that runs as SYSTEM at start up, then starts it. */
    @Override
    public int installAgentService(String appPath, Path agentDir) {
        try {
            Path xml = agentDir.resolve("agent-task.xml");
            writeUtf16(xml, taskXml(appPath));
            // Restart a running agent so it reads the new link.
            CurboxAdmin.runQuietly("schtasks", "/End", "/TN", TASK_NAME);
            if (CurboxAdmin.runQuietly("schtasks", "/Create", "/TN", TASK_NAME, "/XML", xml.toString(), "/F") != 0) return 4;
            return CurboxAdmin.runQuietly("schtasks", "/Run", "/TN", TASK_NAME) == 0 ? 0 : 5;
        } catch (IOException e) {
            System.out.println("Agent install failed: " + e);
            return 1;
        }
    }

    @Override
    public void startAgentService() {
        CurboxAdmin.runQuietly("schtasks", "/Run", "/TN", TASK_NAME);
    }

    /** Chromium browsers read the same policy name, each under its own key. */
    static final String[] CHROMIUM_POLICY_KEYS = {
        "HKLM\\SOFTWARE\\Policies\\Google\\Chrome",
        "HKLM\\SOFTWARE\\Policies\\Microsoft\\Edge",
        "HKLM\\SOFTWARE\\Policies\\BraveSoftware\\Brave",
        "HKLM\\SOFTWARE\\Policies\\YandexBrowser",
        "HKLM\\SOFTWARE\\Policies\\Opera Software\\Opera",
    };
    static final String FIREFOX_DOH_KEY = "HKLM\\SOFTWARE\\Policies\\Mozilla\\Firefox\\DNSOverHTTPS";

    @Override
    public boolean browserPolicies(boolean on) {
        boolean ok = true;
        for (String key : CHROMIUM_POLICY_KEYS) {
            if (on) ok &= CurboxAdmin.runQuietly("reg", "add", key, "/v", "DnsOverHttpsMode", "/t", "REG_SZ", "/d", "off", "/f") == 0;
            else CurboxAdmin.runQuietly("reg", "delete", key, "/v", "DnsOverHttpsMode", "/f");
        }
        for (String value : new String[] {"Enabled", "Locked"}) {
            if (on) ok &= CurboxAdmin.runQuietly("reg", "add", FIREFOX_DOH_KEY, "/v", value, "/t", "REG_DWORD",
                "/d", "Enabled".equals(value) ? "0" : "1", "/f") == 0;
            else CurboxAdmin.runQuietly("reg", "delete", FIREFOX_DOH_KEY, "/v", value, "/f");
        }
        return on && ok;
    }

    /**
     * One .reg file replaces MBSI's lists in every browser at once: Chromium browsers read
     * URLBlocklist, Firefox reads WebsiteFilter (at its next start). Removing a key first
     * drops rules the admin took away.
     */
    @Override
    public boolean browserBlocklist(List<String> rules) {
        StringBuilder reg = new StringBuilder("Windows Registry Editor Version 5.00\r\n\r\n");
        for (String key : CHROMIUM_POLICY_KEYS) {
            String full = key.replace("HKLM\\", "HKEY_LOCAL_MACHINE\\") + "\\URLBlocklist";
            reg.append("[-").append(full).append("]\r\n\r\n");
            if (rules.isEmpty()) continue;
            reg.append("[").append(full).append("]\r\n");
            for (int i = 0; i < rules.size(); i++) {
                reg.append('"').append(i + 1).append("\"=\"").append(rules.get(i)).append("\"\r\n");
            }
            reg.append("\r\n");
        }
        String firefox = FIREFOX_DOH_KEY.replace("HKLM\\", "HKEY_LOCAL_MACHINE\\").replace("\\DNSOverHTTPS", "\\WebsiteFilter");
        reg.append("[-").append(firefox).append("]\r\n\r\n");
        if (!rules.isEmpty()) {
            reg.append("[").append(firefox).append("\\Block]\r\n");
            int n = 1;
            for (String rule : rules) reg.append('"').append(n++).append("\"=\"").append(PcUser.firefoxPattern(rule)).append("\"\r\n");
            reg.append("\r\n");
        }
        try {
            Path file = PcUser.agentDir().resolve("browser-blocklist.reg");
            writeUtf16(file, reg.toString());
            return CurboxAdmin.runQuietly("reg", "import", file.toString()) == 0;
        } catch (IOException e) {
            System.out.println("Browser block list failed: " + e);
            return false;
        }
    }

    /** A deleted start up task comes back, so ending the agent once does not end it for good. */
    @Override
    public boolean repairAgentService(String appPath, Path agentDir) {
        boolean ok = true;
        if (CurboxAdmin.runQuietly("schtasks", "/Query", "/TN", TASK_NAME) != 0) {
            ok = false;
            try {
                Path xml = agentDir.resolve("agent-task.xml");
                writeUtf16(xml, taskXml(appPath));
                CurboxAdmin.runQuietly("schtasks", "/Create", "/TN", TASK_NAME, "/XML", xml.toString(), "/F");
                System.out.println("Start up task was missing; made it again.");
            } catch (IOException e) {
                System.out.println("Could not make the start up task again: " + e);
            }
        }
        if (CurboxAdmin.runQuietly("schtasks", "/Query", "/TN", HELPER_TASK) != 0) {
            ok = false;
            setUpHelper(appPath);
        }
        return ok;
    }

    /** Members of the Administrators group (found by SID, so any Windows language), lower case. */
    static final String ADMINS_SCRIPT = String.join("\n",
        "[Console]::OutputEncoding = [Text.Encoding]::UTF8",
        "$name = (New-Object Security.Principal.SecurityIdentifier 'S-1-5-32-544').Translate([Security.Principal.NTAccount]).Value.Split('\\')[-1]",
        "$g = [ADSI](\"WinNT://./\" + $name + \",group\")",
        "$g.psbase.Invoke('Members') | ForEach-Object { $_.GetType().InvokeMember('Name', 'GetProperty', $null, $_, $null) }");

    @Override
    public Boolean adminSignedIn(Set<String> users) {
        if (users.isEmpty()) return false;
        String encoded = Base64.getEncoder().encodeToString(ADMINS_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded).redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            Set<String> admins = new java.util.HashSet<>();
            for (String line : new String(out, StandardCharsets.UTF_8).split("\\r?\\n")) {
                String key = PcUser.userKey(line.replace("﻿", ""));
                if (!key.isEmpty()) admins.add(key);
            }
            if (admins.isEmpty()) return null;
            for (String user : users) if (admins.contains(user)) return true;
            return false;
        } catch (Exception e) {
            System.out.println("Could not read the Administrators group: " + e);
            return null;
        }
    }

    static String taskXml(String exe) {
        String command = exe.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n"
            + "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n"
            + "  <RegistrationInfo><Description>Curbox for PC: applies the programs and websites blocked by the admin.</Description></RegistrationInfo>\r\n"
            + "  <Triggers><BootTrigger><Enabled>true</Enabled></BootTrigger></Triggers>\r\n"
            + "  <Principals><Principal id=\"Author\"><UserId>S-1-5-18</UserId><RunLevel>HighestAvailable</RunLevel></Principal></Principals>\r\n"
            + "  <Settings>\r\n"
            + "    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\r\n"
            + "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n"
            + "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n"
            + "    <AllowHardTerminate>true</AllowHardTerminate>\r\n"
            + "    <StartWhenAvailable>true</StartWhenAvailable>\r\n"
            + "    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>\r\n"
            + "    <IdleSettings><StopOnIdleEnd>false</StopOnIdleEnd><RestartOnIdle>false</RestartOnIdle></IdleSettings>\r\n"
            + "    <AllowStartOnDemand>true</AllowStartOnDemand>\r\n"
            + "    <Enabled>true</Enabled>\r\n"
            + "    <Hidden>false</Hidden>\r\n"
            + "    <RunOnlyIfIdle>false</RunOnlyIfIdle>\r\n"
            + "    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\r\n"
            + "    <Priority>7</Priority>\r\n"
            + "    <RestartOnFailure><Interval>PT1M</Interval><Count>999</Count></RestartOnFailure>\r\n"
            + "  </Settings>\r\n"
            + "  <Actions Context=\"Author\"><Exec><Command>" + command + "</Command><Arguments>--agent</Arguments></Exec></Actions>\r\n"
            + "</Task>\r\n";
    }

    /**
     * SIDs, so this works in every Windows language. Children first go back to inheriting,
     * which also drops the Users write right that versions before 3.1 gave the usage folder.
     */
    @Override
    public void secureAgentDir(Path agentDir, Path publicDir) {
        // "*" is for icacls, not a file name: Path.resolve("*") throws on Windows.
        CurboxAdmin.runQuietly("icacls", agentDir.toString() + "\\*", "/reset", "/T", "/C", "/Q");
        CurboxAdmin.runQuietly("icacls", agentDir.toString(), "/inheritance:r", "/grant:r",
            SID_SYSTEM + ":(OI)(CI)F", SID_ADMINS + ":(OI)(CI)F", "/Q");
        CurboxAdmin.runQuietly("icacls", publicDir.toString(), "/grant", SID_USERS + ":(OI)(CI)RX", "/Q");
    }

    /** The public folder's own rights already let users read it. */
    @Override
    public void makeReadable(Path file) {
    }

    /**
     * Denied to INTERACTIVE, everyone signed in at the computer, elevated administrators
     * included: deleting and writing. The agent runs as SYSTEM in a task, without that group,
     * so it still can. A Windows administrator could take the folder over by hand; the panel
     * already says when such an account is signed in.
     */
    @Override
    public void lockInstall(Path installDir, Path agentDir, boolean on) {
        for (Path dir : new Path[] {installDir, agentDir}) {
            if (dir == null || !Files.isDirectory(dir)) continue;
            if (on) {
                CurboxAdmin.runQuietly("icacls", dir.toString(), "/deny", SID_INTERACTIVE + ":(OI)(CI)(DE,DC,WD,AD,WEA,WA)", "/Q");
            } else {
                CurboxAdmin.runQuietly("icacls", dir.toString(), "/remove:d", SID_INTERACTIVE, "/Q");
            }
        }
    }

    static volatile String uninstallWritten = "";

    /** "Settings > Apps > MBSI PC > Uninstall" runs the app with --uninstall, which asks for the code. */
    @Override
    public void registerUninstall(String appPath) {
        if (appPath == null) return;
        boolean present = CurboxAdmin.runQuietly("reg", "query", UNINSTALL_KEY_REG, "/v", "UninstallString") == 0;
        if (present && appPath.equals(uninstallWritten)) return;
        Path exe = Paths.get(appPath);
        String version = PcUser.APP_VERSION.replace(" (PC)", "").trim();
        String key = "'HKLM:\\" + UNINSTALL_KEY_REG.substring("HKLM\\".length()) + "'";
        String script = String.join("\n",
            "$k = " + key,
            "New-Item -Path $k -Force | Out-Null",
            "Set-ItemProperty -Path $k -Name DisplayName -Value 'MBSI PC'",
            "Set-ItemProperty -Path $k -Name DisplayVersion -Value " + psQuote(version),
            "Set-ItemProperty -Path $k -Name Publisher -Value 'MBSI'",
            "Set-ItemProperty -Path $k -Name DisplayIcon -Value " + psQuote(appPath),
            "Set-ItemProperty -Path $k -Name InstallLocation -Value " + psQuote(exe.getParent().toString()),
            "Set-ItemProperty -Path $k -Name UninstallString -Value " + psQuote("\"" + appPath + "\" --uninstall"),
            "New-ItemProperty -Path $k -Name NoModify -Value 1 -PropertyType DWord -Force | Out-Null",
            "New-ItemProperty -Path $k -Name NoRepair -Value 1 -PropertyType DWord -Force | Out-Null");
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        if (CurboxAdmin.runQuietly("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded) == 0) {
            uninstallWritten = appPath;
        }
    }

    /** A PowerShell string in single quotes, for paths and names that may hold any letter. */
    static String psQuote(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    /**
     * The removal runs as its own SYSTEM task, so it outlives this process: it waits for it to
     * end, then takes away the tasks, start up entry, running copies, folders, shortcuts and
     * the Apps entry, and last its own task. The script travels encoded in the task, no file
     * that someone else could change before it runs.
     */
    static String removalScript(String appPath, Path agentDir, long waitForPid) {
        // Plain text, not Path: the server's self test runs this on Linux, where "\" is no separator.
        int cut = Math.max(appPath.lastIndexOf('\\'), appPath.lastIndexOf('/'));
        String install = cut > 0 ? appPath.substring(0, cut) : appPath;
        return String.join("\n",
            "$ErrorActionPreference = 'SilentlyContinue'",
            "Wait-Process -Id " + waitForPid + " -Timeout 60",
            // The agent kept the recovery environment off; Reset this PC works again without MBSI.
            "reagentc /enable | Out-Null",
            "schtasks /End /TN " + psQuote(TASK_NAME) + " | Out-Null",
            "schtasks /Delete /TN " + psQuote(TASK_NAME) + " /F | Out-Null",
            "schtasks /Delete /TN " + psQuote(HELPER_TASK) + " /F | Out-Null",
            "Remove-ItemProperty -Path " + psQuote(RUN_KEY) + " -Name " + psQuote(RUN_VALUE),
            "$dir = " + psQuote(install + "\\"),
            "Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($dir, [StringComparison]::OrdinalIgnoreCase) } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }",
            "Start-Sleep -Seconds 2",
            "foreach ($d in @(" + psQuote(install) + ", " + psQuote(agentDir.toString()) + ")) {",
            "  icacls $d /remove:d *S-1-5-4 /C /Q | Out-Null",
            "  Remove-Item -LiteralPath $d -Recurse -Force",
            "}",
            "$places = @([Environment]::GetFolderPath('CommonDesktopDirectory'), [Environment]::GetFolderPath('CommonPrograms'))",
            "$places += Get-ChildItem -LiteralPath (Join-Path $env:SystemDrive 'Users') -Directory | ForEach-Object { Join-Path $_.FullName 'Desktop' }",
            "foreach ($p in $places) { foreach ($n in @('MBSI PC.lnk', 'Curbox for PC.lnk')) { Remove-Item -LiteralPath (Join-Path $p $n) -Force } }",
            "Remove-Item -LiteralPath " + psQuote("HKLM:\\" + UNINSTALL_KEY_REG.substring("HKLM\\".length())) + " -Recurse -Force",
            "schtasks /Delete /TN " + psQuote(REMOVE_TASK) + " /F | Out-Null");
    }

    static String removeTaskXml(String encodedScript) {
        return "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n"
            + "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n"
            + "  <RegistrationInfo><Description>MBSI: removes MBSI PC after the admin's code was given.</Description></RegistrationInfo>\r\n"
            + "  <Principals><Principal id=\"Author\"><UserId>S-1-5-18</UserId><RunLevel>HighestAvailable</RunLevel></Principal></Principals>\r\n"
            + "  <Settings>\r\n"
            + "    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\r\n"
            + "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n"
            + "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n"
            + "    <AllowStartOnDemand>true</AllowStartOnDemand>\r\n"
            + "    <Enabled>true</Enabled>\r\n"
            + "    <Hidden>true</Hidden>\r\n"
            + "    <ExecutionTimeLimit>PT10M</ExecutionTimeLimit>\r\n"
            + "  </Settings>\r\n"
            + "  <Actions Context=\"Author\"><Exec><Command>powershell.exe</Command><Arguments>-NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand "
            + encodedScript + "</Arguments></Exec></Actions>\r\n"
            + "</Task>\r\n";
    }

    @Override
    public boolean removeEverything(String appPath, Path agentDir) {
        if (appPath == null) return false;
        String script = removalScript(appPath, agentDir, ProcessHandle.current().pid());
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        try {
            // A folder only SYSTEM and administrators can write; the agent folder goes last.
            Files.createDirectories(agentDir);
            Path xml = agentDir.resolve("remove-task.xml");
            writeUtf16(xml, removeTaskXml(encoded));
            if (CurboxAdmin.runQuietly("schtasks", "/Create", "/TN", REMOVE_TASK, "/XML", xml.toString(), "/F") != 0) return false;
            return CurboxAdmin.runQuietly("schtasks", "/Run", "/TN", REMOVE_TASK) == 0;
        } catch (IOException e) {
            System.out.println("Could not start the removal: " + e);
            return false;
        }
    }

    @Override
    public Set<String> resetPrograms() {
        return RESET_PROGRAMS;
    }

    /**
     * Off, Shift+Restart > Troubleshoot has no "Reset this PC" and Settings cannot reset either.
     * reagentc /disable only runs when /info says Enabled; /enable runs unless it says Enabled.
     */
    @Override
    public Boolean recoveryEnvironment(boolean on) {
        Boolean state = recoveryStatus();
        if (state != null && state == on) return state;
        if (!on && state == null) return null;
        CurboxAdmin.runQuietly("reagentc", on ? "/enable" : "/disable");
        return recoveryStatus();
    }

    /** reagentc /info read; null when it failed or printed no status word known here. */
    static Boolean recoveryStatus() {
        try {
            Process p = new ProcessBuilder("reagentc", "/info").redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            // Printed in the console code page, which Java does not know here: try the likely
            // ones. The packaged runtime has no extra charsets, so missing ones are skipped.
            for (String charset : new String[] {"UTF-8", "IBM866", "windows-1251"}) {
                if (!java.nio.charset.Charset.isSupported(charset)) continue;
                Boolean state = parseReagentInfo(new String(out, java.nio.charset.Charset.forName(charset)));
                if (state != null) return state;
            }
            return null;
        } catch (Exception e) {
            System.out.println("Could not read the recovery environment: " + e);
            return null;
        }
    }

    /** "Windows RE status:   Enabled" -> true; the first line whose value is a status word counts. */
    static Boolean parseReagentInfo(String text) {
        for (String line : text.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String value = line.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            if (RE_DISABLED.contains(value)) return false;
            if (RE_ENABLED.contains(value)) return true;
        }
        return null;
    }

    /**
     * Two ways in, so a closed helper comes back: the machine Run key at every sign in, and a
     * task for the Users group that the agent can start again for signed in users.
     */
    @Override
    public void setUpHelper(String appPath) {
        String value = "\"" + appPath + "\" --helper";
        String script = "New-ItemProperty -Path '" + RUN_KEY + "' -Name '" + RUN_VALUE + "' -Value '"
            + value.replace("'", "''") + "' -PropertyType String -Force | Out-Null";
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        CurboxAdmin.runQuietly("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded);
        try {
            Path xml = PcUser.agentDir().resolve("helper-task.xml");
            writeUtf16(xml, helperTaskXml(appPath));
            CurboxAdmin.runQuietly("schtasks", "/Create", "/TN", HELPER_TASK, "/XML", xml.toString(), "/F");
        } catch (IOException e) {
            System.out.println("Helper task failed: " + e);
        }
    }

    @Override
    public void startHelpers() {
        CurboxAdmin.runQuietly("schtasks", "/Run", "/TN", HELPER_TASK);
    }

    /** The owner of each Explorer, the Windows desktop, is a signed in user. */
    @Override
    public Set<String> signedInUsers() {
        Set<String> users = new java.util.TreeSet<>();
        ProcessHandle.allProcesses().forEach(process -> {
            try {
                ProcessHandle.Info info = process.info();
                if (!info.command().isPresent() || !info.user().isPresent()) return;
                String exe = Paths.get(info.command().get()).getFileName().toString().toLowerCase(Locale.ROOT);
                if ("explorer.exe".equals(exe)) users.add(PcUser.userKey(info.user().get()));
            } catch (Exception ignored) {
                // A process that ended or cannot be read.
            }
        });
        users.remove("");
        return users;
    }

    static String helperTaskXml(String exe) {
        String command = exe.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n"
            + "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n"
            + "  <RegistrationInfo><Description>MBSI: counts use and shows the admin's messages for each signed in user.</Description></RegistrationInfo>\r\n"
            + "  <Triggers><LogonTrigger><Enabled>true</Enabled></LogonTrigger></Triggers>\r\n"
            + "  <Principals><Principal id=\"Users\"><GroupId>S-1-5-32-545</GroupId><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>\r\n"
            + "  <Settings>\r\n"
            + "    <MultipleInstancesPolicy>Parallel</MultipleInstancesPolicy>\r\n"
            + "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n"
            + "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n"
            + "    <AllowHardTerminate>true</AllowHardTerminate>\r\n"
            + "    <StartWhenAvailable>true</StartWhenAvailable>\r\n"
            + "    <AllowStartOnDemand>true</AllowStartOnDemand>\r\n"
            + "    <Enabled>true</Enabled>\r\n"
            + "    <Hidden>true</Hidden>\r\n"
            + "    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\r\n"
            + "  </Settings>\r\n"
            + "  <Actions Context=\"Users\"><Exec><Command>" + command + "</Command><Arguments>--helper</Arguments></Exec></Actions>\r\n"
            + "</Task>\r\n";
    }

    /** Task Scheduler reads UTF-16 little endian with a byte order mark. */
    static void writeUtf16(Path file, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[body.length + 2];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(body, 0, withBom, 2, body.length);
        Files.write(file, withBom);
    }

    @Override
    public ProcessBuilder frontWindowReader() {
        String script = TRACKER_SCRIPT.replace("HELPER_PID", Long.toString(ProcessHandle.current().pid()));
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        return new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
            "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded).directory(CurboxAdmin.neutralDir());
    }

    @Override
    public String usageKey(String program) {
        return program.trim().toLowerCase(Locale.ROOT) + ".exe";
    }

    @Override
    public Set<String> idleFrontPrograms() {
        return TRACK_SKIP;
    }
}
