package app.pipo.nativeapp.ui

import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val WelcomeBackground = Color(0xFFF6F7F3)
private val WelcomeInk = Color(0xFF141817)
private val WelcomeMuted = Color(0xFF747975)

/** Native layout reconstructed from the approved light-ribbon welcome concept. */
@Composable
internal fun WelcomeScreen(onConnect: () -> Unit, onBrowse: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(WelcomeBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        BoxWithConstraints(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
            val compact = maxHeight < 740.dp
            val narrow = maxWidth < 360.dp
            val pageInset = if (narrow) 24.dp else 28.dp
            val heroHeight = (maxWidth * 0.60f).coerceIn(190.dp, 330.dp)
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight).padding(top = if (compact) 18.dp else 44.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = pageInset)) {
                    WelcomeBrand()
                    Spacer(Modifier.height(if (compact) 34.dp else 60.dp))
                    Text("嗨，欢迎来到 PIPO", color = WelcomeInk, fontSize = 19.sp, lineHeight = 28.sp)
                    Spacer(Modifier.height(22.dp))
                    Text(
                        "好音乐，\n也在等你。",
                        color = WelcomeInk,
                        fontSize = if (narrow) 42.sp else 46.sp,
                        lineHeight = if (narrow) 54.sp else 60.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-1).sp,
                    )
                    Spacer(Modifier.height(20.dp))
                    Text(
                        "带上你的歌单，遇见新的喜欢。",
                        color = WelcomeMuted, fontSize = 16.sp, lineHeight = 24.sp,
                    )
                }

                WelcomeRibbon(Modifier.fillMaxWidth().height(heroHeight))

                Column(
                    Modifier.fillMaxWidth().padding(horizontal = pageInset),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "让熟悉的旋律，带来一点新鲜。",
                        modifier = Modifier.fillMaxWidth(),
                        color = WelcomeMuted, fontSize = 15.sp, lineHeight = 23.sp,
                    )
                    Spacer(Modifier.height(26.dp))
                    val connectPress = remember { MutableInteractionSource() }
                    val browsePress = remember { MutableInteractionSource() }
                    Button(
                        interactionSource = connectPress,
                        onClick = onConnect,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = WelcomeInk, contentColor = Color.White),
                        elevation = null,
                    ) {
                        Row(Modifier.fillMaxWidth().pipoPressMotion(connectPress), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(24.dp))
                            Text(
                                "连接我的音乐", modifier = Modifier.weight(1f), textAlign = TextAlign.Center,
                                fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold,
                            )
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("支持网易云音乐 · QQ 音乐", color = WelcomeMuted, fontSize = 13.sp, lineHeight = 20.sp)
                    Spacer(Modifier.height(14.dp))
                    TextButton(onClick = onBrowse, interactionSource = browsePress, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("先逛逛", modifier = Modifier.pipoPressMotion(browsePress), color = WelcomeInk, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun WelcomeBrand() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(27.dp, 30.dp)) {
            val heights = floatArrayOf(0.24f, 0.56f, 0.9f, 0.56f, 0.24f)
            heights.forEachIndexed { index, height ->
                val x = size.width * (0.08f + index * 0.21f)
                drawLine(
                    WelcomeInk,
                    Offset(x, size.height * (1f - height) / 2f),
                    Offset(x, size.height * (1f + height) / 2f),
                    strokeWidth = 2.2.dp.toPx(), cap = StrokeCap.Round,
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Text("PIPO", color = WelcomeInk, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 6.sp)
        Spacer(Modifier.width(9.dp))
        Box(Modifier.size(5.dp).background(Color(0xFF79CBAA), CircleShape))
    }
}
