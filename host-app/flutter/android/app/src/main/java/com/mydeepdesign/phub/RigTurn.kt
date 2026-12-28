package com.mydeepdesign.phub

import org.json.JSONObject

/** Synchronous, off-main-thread turn. The native library is bundled only when PHUB_RIG is enabled. */
internal class RigTurn(private val transport: (JSONObject) -> JSONObject) {
    init { System.loadLibrary("phub_rig") }
    private external fun run(input: ByteArray): ByteArray
    @Suppress("unused")
    fun exchange(bytes: ByteArray) = transport(JSONObject(bytes.decodeToString())).toString().toByteArray()

    fun invoke(request: JSONObject): JSONObject {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        return JSONObject(run(request.toString().toByteArray()).decodeToString())
    }
}
