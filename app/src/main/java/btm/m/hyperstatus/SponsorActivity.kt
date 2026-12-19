package btm.m.hyperstatus

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import btm.m.hyperstatus.ui.util.ApplySystemBars
import btm.m.hyperstatus.ui.util.PageScaffold
import btm.m.hyperstatus.ui.util.isInDarkTheme
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 赞助页：展示微信赞赏码和支付宝收款码。
 */
class SponsorActivity : ComponentActivity() {

    private lateinit var ui: UiPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = UiPrefs(this)

        setContent {
            val controller = remember { ThemeController(UiPrefs.modeOf(ui.themeMode)) }
            MiuixTheme(controller = controller) {
                ApplySystemBars(isInDarkTheme())
                SponsorScreen()
            }
        }
    }

    @Composable
    private fun SponsorScreen() {
        PageScaffold(
            title = "赞助",
            isBlurEnabled = ui.blurEnabled,
            extraBottomPadding = 40.dp,
            onBack = { finish() },
        ) {
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 12.dp, bottom = 4.dp),
                ) {
                    BasicComponent(
                        title = "感谢支持",
                        summary = "HyperStatus 是个人开发项目，赞助会用于后续维护和更新。",
                    )
                }
            }

            item { SmallTitle(text = "微信赞赏") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Image(
                        painter = painterResource(R.drawable.sponsor_wechat),
                        contentDescription = "微信赞赏码",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 520.dp)
                            .padding(8.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            }

            item { SmallTitle(text = "支付宝") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Image(
                        painter = painterResource(R.drawable.sponsor_alipay),
                        contentDescription = "支付宝收款码",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 560.dp)
                            .padding(8.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
        }
    }
}
