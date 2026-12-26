package app.ridedeck

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** First screen: is this phone the display on the bike, or the phone in the pocket? */
class RoleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ridedeck", Context.MODE_PRIVATE)
        val role = prefs.getString("role", null)
        if (role != null && !intent.getBooleanExtra("choose", false)) {
            open(role)
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#0B0D10"))
        }
        box.addView(TextView(this).apply {
            text = "What is this phone?"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, pad)
        })
        fun choice(label: String, value: String) = Button(this).apply {
            text = label
            textSize = 17f
            isAllCaps = false
            minHeight = pad * 3
            setOnClickListener {
                prefs.edit().putString("role", value).apply()
                open(value)
            }
        }
        box.addView(choice("Display: mounted on the bike", "display"), LinearLayout.LayoutParams(-1, -2))
        box.addView(choice("My phone: stays in my pocket", "phone"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = pad / 2 })
        setContentView(box)
    }

    private fun open(role: String) {
        startActivity(Intent(this, if (role == "display") DisplayActivity::class.java else PhoneActivity::class.java))
        finish()
    }
}
