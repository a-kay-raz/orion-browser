package app.ember.browser.adblock

/** JNI bindings to rust/adblock-jni (Brave adblock-rust). Handles are opaque native pointers. */
object AdblockNative {
    init {
        System.loadLibrary("ember_adblock")
    }

    /** trusted[i] = list i comes from uBlock Origin and may use its "trusted-*" scriptlets. */
    @JvmStatic external fun createFromLists(lists: Array<String>, trusted: BooleanArray): Long
    @JvmStatic external fun deserialize(data: ByteArray): Long
    @JvmStatic external fun serialize(handle: Long): ByteArray?
    @JvmStatic external fun destroy(handle: Long)

    /** Scriptlet + redirect resources (JSON). Only before the engine is shared. Returns the count, -1 on error. */
    @JvmStatic external fun useResources(handle: Long, json: String): Int

    /** null = allow, "@@" = allow by exception rule, "" = block, else a data: URL (redirect stub). */
    @JvmStatic external fun check(handle: Long, url: String, sourceUrl: String, type: String, method: String): String?

    /** JSON: {"hide":[], "exceptions":[], "generichide":bool, "script":"", "procedural":[]} */
    @JvmStatic external fun cosmetic(handle: Long, url: String): String?

    /** JSON array of selectors */
    @JvmStatic external fun hiddenClassIdSelectors(handle: Long, classes: Array<String>, ids: Array<String>, exceptions: Array<String>): String?
}
