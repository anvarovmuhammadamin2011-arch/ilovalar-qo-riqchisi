import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the computer agent (PcUser) needs from the operating system. The agent itself,
 * its sync with the admin and its rules are the same everywhere; only these parts differ.
 * Picked once per process by {@link #current()}; the server never calls it.
 */
interface PcOs {

    /** "windows", "linux" or "mac": the platform the admin panel shows. */
    String platform();

    String osVersion();

    String computerName();

    /** Default folder for the agent's link and log, unless CURBOX_AGENT_DIR says otherwise. */
    Path defaultAgentDir();

    /** Default hosts file, unless CURBOX_HOSTS_FILE says otherwise. */
    Path defaultHostsFile();

    /** Line break used when this agent writes its part of the hosts file. */
    String hostsNewline();

    /** Makes a changed hosts file apply right away. */
    void flushDns();

    /** Programs never closed, even when blocked: the system needs them, or MBSI does. */
    Set<String> essential();

    /** A blocked program name from the admin as the key running programs are matched by. */
    String blockKey(String app);

    /**
     * True for a program in a folder only admins can change (the system, Program Files):
     * installed by an admin, so it never waits for the admin's approval as a new program.
     */
    boolean adminInstalled(String path);

    /** The key of a running program, or null when it cannot be read. */
    String processKey(ProcessHandle process);

    /**
     * Programs people can start on this computer, as [{"p": key, "l": label}], sorted by
     * label. Null when the scan failed, so the last list is kept.
     */
    List<Map<String, Object>> scanPrograms(Path workDir);

    /** Runs this app again with admin rights; non zero when refused or failed. */
    int runElevated(String exe, String flag, String argument);

    /** With admin rights: registers the agent to start with the computer and starts it. 0 on success. */
    int installAgentService(String appPath, Path agentDir);

    /** Starts the installed agent now, if the system knows it. */
    void startAgentService();

    /**
     * With admin rights, at agent start: only the system and admins may change the agent's
     * folder (its link, rules and usage); users may only read the public folder inside it.
     */
    void secureAgentDir(Path agentDir, Path publicDir);

    /** Lets users read a file the agent wrote in its public folder (the helper key, the managed mark). */
    void makeReadable(Path file);

    /** With admin rights, at agent start: makes the helper start in every user's session. */
    void setUpHelper(String appPath);

    /** Asks the system to start the helper in the sessions of signed in users. */
    void startHelpers();

    /** Users with a desktop session right now, as {@link PcUser#userKey} names. */
    Set<String> signedInUsers();

    /**
     * A process printing "pid|idle ms|program" every 5 seconds for the window in front,
     * read by the usage helper in the signed in user's session.
     */
    ProcessBuilder frontWindowReader();

    /** The program name the front window reader printed, as a usage key. */
    String usageKey(String program);

    /** Front programs that mean nobody is using the computer (lock screen, sign in). */
    Set<String> idleFrontPrograms();

    /**
     * With admin rights: browsers resolve names through the system, which reads the hosts
     * file, instead of their own "secure DNS" that would skip blocked websites. Off (false)
     * removes these browser rules again. True when they are in place.
     */
    default boolean browserPolicies(boolean on) {
        return false;
    }

    /**
     * With admin rights: browsers block these sites themselves, whole domains and parts like
     * youtube.com/shorts, which the hosts file cannot do. Empty removes MBSI's list. Each entry
     * is already checked by {@link PcUser#blocklistRules}. True when the list is in place.
     */
    default boolean browserBlocklist(List<String> rules) {
        return false;
    }

    /** With admin rights: true when the agent's start up entry exists; else it is made again. */
    default boolean repairAgentService(String appPath, Path agentDir) {
        return true;
    }

    /**
     * True when a signed in user is an administrator of this computer, and so could stop or
     * remove MBSI; null when it cannot be told.
     */
    default Boolean adminSignedIn(Set<String> users) {
        return null;
    }

    /**
     * With admin rights: people at the computer, administrators too, cannot delete or change
     * the program and its data folder; the agent still can. Off before an update or removal.
     */
    default void lockInstall(Path installDir, Path agentDir, boolean on) {
    }

    /** With admin rights: the entry in the system's list of programs; its Uninstall asks for the admin's code. */
    default void registerUninstall(String appPath) {
    }

    /**
     * With admin rights: removes the program, its agent, data, shortcuts and start up entries
     * once this process has ended. False when the removal could not be started.
     */
    default boolean removeEverything(String appPath, Path agentDir) {
        return false;
    }

    /**
     * Programs that wipe the computer, and MBSI with it (reset, restore to an older point), as
     * {@link #processKey} keys. A linked agent closes them unless the admin's code allowed them.
     * None where there is no such thing (Linux).
     */
    default Set<String> resetPrograms() {
        return Set.of();
    }

    /**
     * With admin rights: turns the system's recovery environment on or off, so its own "reset"
     * menu at start up is there or not. Its state afterwards; null when it cannot be told.
     */
    default Boolean recoveryEnvironment(boolean on) {
        return null;
    }

    static PcOs current() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (name.startsWith("windows")) return PcWindows.INSTANCE;
        if (name.startsWith("linux")) return PcLinux.INSTANCE;
        if (name.startsWith("mac")) return PcMac.INSTANCE;
        throw new UnsupportedOperationException("MBSI for computers does not support " + name + " yet.");
    }
}
