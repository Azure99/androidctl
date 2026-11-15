package android.icu.lang

import com.ibm.icu.lang.UCharacter as IcuUCharacter

// Run text matching against real ICU in JVM tests instead of the Android SDK stub.
object UCharacter {
    @JvmStatic
    fun foldCase(
        value: String,
        defaultMapping: Boolean,
    ): String = IcuUCharacter.foldCase(value, defaultMapping)
}
