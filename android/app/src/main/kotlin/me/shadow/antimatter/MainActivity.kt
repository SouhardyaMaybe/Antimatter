package me.shadow.antimatter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import me.shadow.antimatter.ui.theme.AntimatterTheme

class MainActivity : ComponentActivity() {

    external fun helloFromRust(): String

    companion object {
        init {
            System.loadLibrary("antimatter")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AntimatterTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Greeting(helloFromRust())
                }
            }
        }
    }
}

@Composable
fun Greeting(message: String) {
    Text(text = message)
}
