// The launch arguments of the UI tests, which the iOS app reads from `ProcessInfo.processInfo.arguments` in Debug builds
// (`-UmbraUITestFixture`, `-UmbraUITestReset`, `-UmbraUITestFixtureSyncSeconds 2`, …). On Android they are the extras of
// the intent that started the app, one extra an argument under the iOS argument's name: a Boolean `true` is the flag
// alone, any other value the flag and its value. Read once, from the first activity of the process; a UI test starts
// the app afresh for each case. Debug builds read them under Robolectric only, where the screen tests run, since on a
// device any app can start the launcher activity with extras; a release build reads none (`Fixtures.arguments`).
//
// Android's stand-in for the iOS app's launch arguments.

package umbra.app

object LaunchArguments {
    /** The arguments, as iOS lists them: each flag, then its value when it has one. Empty in a release build. */
    @Volatile
    var arguments: List<String> = emptyList()

    fun contains(name: String): Boolean = arguments.contains(name)

    /** The value after `name`; null when it is not given, or is the last argument. */
    fun value(name: String): String? {
        val list = arguments
        val i = list.indexOf(name)
        return if (i >= 0 && i + 1 < list.size) list[i + 1] else null
    }
}
