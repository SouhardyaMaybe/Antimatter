package me.shadow.antimatter

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    external fun helloFromRust(): String

    companion object {
        init {
            System.loadLibrary("antimatter")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val textView = TextView(this)
        textView.text = helloFromRust()
        textView.textSize = 24f
        setContentView(textView)
    }
}
