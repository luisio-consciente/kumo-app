package app.kumo.leitor

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout

/** Só na montagem de prova: mostra o quadrinho da tela inicial em três tamanhos, do jeito que o Android monta ele. */
class Vitrine : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); val d = resources.displayMetrics.density; val L = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.rgb(96, 125, 139)) }; setContentView(L)
        for ((w, h) in listOf(170 to 170, 340 to 150, 84 to 96)) { val f = FrameLayout(this); f.addView(Quadro.vista(this).apply(applicationContext, f)); L.addView(f, LinearLayout.LayoutParams((w * d).toInt(), (h * d).toInt()).apply { setMargins(0, 0, 0, (18 * d).toInt()) }) }
    }
}
