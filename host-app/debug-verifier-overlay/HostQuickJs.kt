package __PACKAGE__

/**
 * Thin JNI surface for the qjs-jni owned native library. The C entry points are
 * `Java_com_mydeepdesign_phub_HostQuickJs_nativeCreate` etc., so this object must stay in
 * the app's root package (`com.mydeepdesign.phub`), not the `.service` AIDL package.
 */
object HostQuickJs {
    init {
        System.loadLibrary("phub_service_runtime")
    }

    /** Returns 0 on success; nonzero error code otherwise. */
    external fun nativeCreate(instanceName: String, heapBytes: Int, stackBytes: Int, execSliceMs: Int, restricted: Boolean = false): Long

    /**
     * Loads the verified service.js text from a read-only ParcelFileDescriptor.
     * Success: {"ok":true}  Failure: {"ok":false,"error":{"code":"...","message":"..."}}
     */
    external fun nativeLoad(handle: Long, fd: Int, length: Int, sha256Hex: String): String

    /** Dispatch one ServiceWireRequest JSON. Always returns a ServiceWireResponse JSON. */
    external fun nativeDispatch(handle: Long, requestJson: String): String

    /** Resolves a pending `ctx.ble/storage` host request inside the worker JS context. */
    external fun nativeHostResolve(handle: Long, payloadJson: String)

    /** Delivers a BLE notification to a worker subscription listener. */
    external fun nativeHostEvent(handle: Long, payloadJson: String)

    /** Stamps the trusted bootstrap/invoke session used by host-port commands. */
    external fun nativeSetSession(handle: Long, sessionId: String, requestId: String)

    /** Runs the JS job queue for up to timeoutMs, returning a JSON array of outbound events. */
    external fun nativePump(handle: Long, timeoutMs: Int): String

    external fun nativeInterrupt(handle: Long)
    external fun nativeClose(handle: Long)
    external fun nativeDestroy(handle: Long)
    external fun nativeVersion(): String
}
