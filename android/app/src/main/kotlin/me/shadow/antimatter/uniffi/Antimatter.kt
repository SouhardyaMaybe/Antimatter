package me.shadow.antimatter.uniffi

class Antimatter private constructor(
    private val ffi: AntimatterFFI
) {
    fun hello(): String = ffi.hello()

    companion object {
        @JvmStatic
        fun create(): Antimatter {
            AntimatterFFI.loadLibrary()
            Antimatter(AntimatterFFI())
        }
    }
}

private class AntimatterFFI {
    private external fun nativeHello(): String

    fun hello(): String = nativeHello()

    companion object {
        @JvmStatic
        fun loadLibrary() {
            System.loadLibrary("antimatter")
        }
    }
}
