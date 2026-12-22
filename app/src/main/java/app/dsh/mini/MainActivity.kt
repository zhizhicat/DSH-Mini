package app.dsh.mini

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * DSH-Mini 主页（方案 B 状态卡 · 极简黑白 · 跟随系统）
 * 0.0.1 骨架占位：P2 引擎底座接入后换成三态按钮。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            val bg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
            val fg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
            val card = if (dark) Color(0xFF141414) else Color(0xFFF5F5F5)
            val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .padding(20.dp),
                verticalArrangement = Arrangement.Top
            ) {
                Text(
                    text = "DSH-Mini",
                    color = fg,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 24.dp)
                )
                Spacer(Modifier.height(24.dp))

                // 引擎状态卡
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(card, RoundedCornerShape(16.dp))
                        .padding(20.dp)
                ) {
                    Column {
                        Text("引擎状态", color = fg, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        Text("未安装 · 等待 P2 引擎底座接入", color = sub, fontSize = 13.sp)
                    }
                }

                Spacer(Modifier.height(16.dp))

                Text(
                    "免 root · 零容器 · 版本自由\n非官方第三方壳 · MIT",
                    color = sub,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }
    }
}
