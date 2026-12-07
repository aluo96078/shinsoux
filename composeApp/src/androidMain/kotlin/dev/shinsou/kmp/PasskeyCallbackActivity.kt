package dev.shinsou.kmp

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 接 `shinsou://auth/callback`（Passkey 瀏覽器交接導回 App）的無畫面轉接 Activity。
 *
 * 不直接用 [MainActivity] 接：Custom Tab 導向自訂 scheme 會在 Tab 之上開一個新的 Activity 實例，
 * Tab 還留在畫面上。這裡先完整驗證並把授權碼交給等待中的交接（無效就只 finish），通過才以 CLEAR_TOP | SINGLE_TOP 叫回原本的
 * [MainActivity]，Tab 與這個轉接頁都會被清掉（做法同 AppAuth）。因此 [MainActivity] 的 intent filter
 * 不涵蓋 `auth` 主機，其餘 `shinsou://` 連結照舊由它處理。
 */
class PasskeyCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 無效的回呼（別的程式送來、state 不符、沒有進行中的交接、非階層式網址）直接結束，不叫起主畫面。
        if (AndroidPasskeyAuthenticator.onCallback(intent?.data)) {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }
}
