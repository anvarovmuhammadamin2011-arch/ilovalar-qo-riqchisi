package neth.iecal.curbox.data.models

/**
 * The ways the user can later switch uninstall protection back off.
 */
enum class AntiUninstallMode {
    /** Protection lifts the moment the correct password is entered. */
    PASSWORD,

    /** Kept so older stored settings still load. It no longer lifts protection. */
    TIMED,

    /** Kept so older stored settings still load. It no longer lifts protection. */
    COOLDOWN
}

data class AntiUninstallConfig(
    val isEnabled: Boolean = false,
    val mode: AntiUninstallMode = AntiUninstallMode.PASSWORD,

    /** SHA-256 hash of the password. Only used in [AntiUninstallMode.PASSWORD]. */
    val passwordHash: String = "",

    /** Kept so older stored settings still load. Only [AntiUninstallMode.PASSWORD] is used. */
    val timedUnlockDays: Int = 7,

    /** Kept so older stored settings still load. Only [AntiUninstallMode.PASSWORD] is used. */
    val unlockRequestedAtMs: Long = 0L,

    /**
     * Turned on from the Protection screen for Curbox Admin. Then [passwordHash] is the
     * admin's six digit code verifier, kept in step by AdminLinkBlocker.
     */
    val adminManaged: Boolean = false
)
