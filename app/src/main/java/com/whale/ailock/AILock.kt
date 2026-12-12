package com.whale.ailock

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this)
        text.text = "太棒了！爸爸的红米手机，64位打包成功！"
        text.textSize = 26f
        text.setPadding(50, 200, 50, 50)
        setContentView(text)
    }
}
