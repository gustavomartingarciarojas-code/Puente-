package ar.trainingwraps.puente

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import ar.trainingwraps.puente.Protocolo.msg
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * TABLET. Mantiene la conexión con el celular y una franja finita en el borde de la pantalla.
 * Cuando el puntero toca la franja, abre CapturaOverlay (o CapturaActivity de respaldo),
 * que manda mouse y teclado al celular.
 */
class EmisorService : Service() {

    companion object {
        @Volatile var activo: EmisorService? = null
        @Volatile var estado: String = "Apagado"
        const val CANAL = "puente"
        const val DETENER = "ar.trainingwraps.puente.DETENER"
        /** Con el celular en pausa, cada cuánto se comprueba (un solo mensaje) que la conexión sigue viva. */
        const val CONTROL_EN_PAUSA = 180_000
        const val ESPERA_MIN = 3000L
        const val ESPERA_MAX = 30_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ajustes: Ajustes
    private lateinit var wm: WindowManager
    @Volatile private var conexion: Conexion? = null
    @Volatile private var corriendo = false
    // El celular apagó la pantalla: no se mandan latidos y la franja se oculta.
    @Volatile private var pausado = false
    private var hilo: Thread? = null
    private var franja: View? = null
    private var bloqueadaHasta = 0L
    private var esperandoCaptura = false

    val conectado: Boolean get() = conexion?.abierta == true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DETENER) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (corriendo) {
            // Cambiaron los datos (o se tocó Conectar): reconectar ya, sin esperar.
            conexion?.cerrar()
            hilo?.interrupt()
            return START_STICKY
        }
        corriendo = true
        activo = this
        ajustes = Ajustes(this)
        wm = getSystemService(WindowManager::class.java)!!
        crearCanal()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notificacion("Buscando el celular…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notificacion("Buscando el celular…"))
        }
        bucleConexion()
        main.postDelayed(ping, 4000)
        return START_STICKY
    }

    override fun onDestroy() {
        corriendo = false
        main.removeCallbacksAndMessages(null)
        CapturaOverlay.cerrarSiAbierta(false)
        CapturaActivity.cerrarSiAbierta(false)
        conexion?.cerrar()
        conexion = null
        quitarFranja()
        if (activo === this) activo = null
        estado = "Apagado"
        super.onDestroy()
    }

    fun enviar(m: ByteArray) {
        conexion?.enviar(m)
    }

    private val ping = object : Runnable {
        override fun run() {
            if (!pausado) conexion?.enviar(msg(Protocolo.PING))
            if (corriendo) main.postDelayed(this, 4000)
        }
    }

    private fun estado(s: String) {
        estado = s
        main.post {
            if (corriendo) getSystemService(NotificationManager::class.java)!!.notify(1, notificacion(s))
        }
    }

    // ---------------------------------------------------------------- red

    private fun dormir(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    private fun bucleConexion() {
        val t = Thread {
            // Si el celular no responde, cada reintento espera el doble (3 s, 6 s… hasta 30 s)
            // para no tener las dos radios Wi-Fi despiertas toda la noche.
            var espera = ESPERA_MIN
            while (corriendo) {
                pausado = false
                val ip = ajustes.ip
                if (ip.isBlank()) {
                    estado("Falta la dirección del celular")
                    dormir(3000); continue
                }
                var c: Conexion? = null
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(ip, Protocolo.PUERTO), 4000)
                    // El celular manda PING cada 4 s: si pasan 15 s sin nada, la conexión está
                    // colgada y se cierra la captura (antes quedaba trabada tragándose los clics).
                    s.soTimeout = 15000
                    c = Conexion(s)
                    c.enviar(msg(Protocolo.HOLA) {
                        it.writeInt(Protocolo.MAGIA)
                        it.writeInt(Protocolo.VERSION)
                        it.writeUTF(ajustes.pinRemoto)
                        it.writeByte(ajustes.lado)
                        it.writeFloat(ajustes.sensibilidad)
                    })
                    val ent = c.entrada
                    when (ent.readByte()) {
                        Protocolo.OK -> { ent.readInt(); ent.readInt() }
                        Protocolo.ERROR -> {
                            estado(ent.readUTF())
                            c.cerrar()
                            dormir(5000); continue
                        }
                        else -> throw IOException("Respuesta desconocida")
                    }
                    conexion = c
                    espera = ESPERA_MIN
                    estado("Conectado: llevá el puntero al borde " + (if (ajustes.lado == 0) "derecho" else "izquierdo"))
                    main.post { mostrarFranja() }
                    while (c.abierta) {
                        val tipo = try { ent.readByte() } catch (e: SocketTimeoutException) {
                            // En pausa el silencio es normal: un solo mensaje de control. Si la conexión
                            // murió mientras tanto, ese envío falla y se reconecta.
                            if (pausado) { c.enviar(msg(Protocolo.PING)); continue } else throw e
                        }
                        when (tipo) {
                            Protocolo.SALIR -> { ent.readFloat(); main.post { volvioDelCelular() } }
                            Protocolo.PING -> {}
                            Protocolo.PAUSA -> {
                                pausado = true
                                c.tiempoLimite(CONTROL_EN_PAUSA)
                                main.post { celularDormido() }
                            }
                            Protocolo.SIGUE -> {
                                pausado = false
                                c.tiempoLimite(15000)
                                main.post { celularDespierto() }
                            }
                            else -> throw IOException("Mensaje desconocido")
                        }
                    }
                } catch (_: Exception) {
                }
                c?.cerrar()
                conexion = null
                main.post {
                    CapturaOverlay.cerrarSiAbierta(false)
                    CapturaActivity.cerrarSiAbierta(false)
                    quitarFranja()
                }
                pausado = false
                if (corriendo) {
                    estado("Sin conexión con el celular, reintentando… (¿mismo Wi-Fi? ¿Puente activo en Accesibilidad?)")
                    dormir(espera)
                    espera = (espera * 2).coerceAtMost(ESPERA_MAX)
                }
            }
        }
        t.isDaemon = true
        t.name = "puente-emisor"
        hilo = t
        t.start()
    }

    // ---------------------------------------------------------------- franja del borde

    /** El celular apagó la pantalla: devolver el puntero a la tablet y esconder la franja. */
    private fun celularDormido() {
        esperandoCaptura = false
        CapturaOverlay.cerrarSiAbierta(false)
        CapturaActivity.cerrarSiAbierta(false)
        quitarFranja()
        estado("En pausa: el celular tiene la pantalla apagada. Prendela para volver a usar el puntero")
    }

    private fun celularDespierto() {
        if (!conectado) return
        mostrarFranja()
        estado("Conectado: llevá el puntero al borde " + (if (ajustes.lado == 0) "derecho" else "izquierdo"))
    }

    private fun mostrarFranja() {
        if (franja != null || !corriendo || !conectado || pausado) return
        if (!Settings.canDrawOverlays(this)) {
            estado("Falta el permiso «Mostrar sobre otras apps»")
            return
        }
        val v = View(this)
        v.setBackgroundColor(0x5500E5FF)
        v.setOnHoverListener { vista, e -> alPasar(vista, e); false }
        val anchoPx = (4 * resources.displayMetrics.density).toInt().coerceAtLeast(3)
        val lp = WindowManager.LayoutParams(
            anchoPx,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or (if (ajustes.lado == 0) Gravity.RIGHT else Gravity.LEFT)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.fitInsetsTypes = 0
        try {
            wm.addView(v, lp)
            franja = v
        } catch (e: Exception) {
            estado("No se pudo mostrar la franja del borde: ${e.message}")
        }
    }

    private fun quitarFranja() {
        val v = franja ?: return
        franja = null
        try { wm.removeView(v) } catch (_: Exception) { }
    }

    private fun alPasar(v: View, e: MotionEvent) {
        val a = e.actionMasked
        if (a != MotionEvent.ACTION_HOVER_ENTER && a != MotionEvent.ACTION_HOVER_MOVE) return
        if (SystemClock.uptimeMillis() < bloqueadaHasta) return
        if (CapturaActivity.actual != null || CapturaOverlay.actual != null || esperandoCaptura) return
        if (pausado) return
        val c = conexion ?: return
        val f = if (v.height > 0) (e.y / v.height).coerceIn(0f, 1f) else 0.5f
        c.enviar(msg(Protocolo.ENTRAR) { it.writeFloat(f) })
        esperandoCaptura = true
        // Primero la ventana superpuesta (no saca de primer plano a la app de abajo);
        // si no se puede, la pantalla transparente de siempre.
        // 1.5: se prueba SIEMPRE primero la ventana superpuesta. Antes, si fallaba una sola vez,
        // quedaba fijo el respaldo (que HyperOS puede bloquear) y el puntero no pasaba más al celular.
        if (!CapturaOverlay.abrir(this)) abrirActividad()
    }

    /** Respaldo (método de la 1.2): abre CapturaActivity. */
    private fun abrirActividad() {
        val i = Intent(this, CapturaActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        try { startActivity(i) } catch (_: Exception) { }
        // Si Android no dejó abrir la captura, devolver el control y avisar.
        main.postDelayed({
            if (esperandoCaptura) {
                esperandoCaptura = false
                conexion?.enviar(msg(Protocolo.SOLTAR))
                estado("Android no dejó abrir la captura: revisá el permiso de ventanas emergentes en segundo plano (paso 2)")
                pausarFranja()
            }
        }, 1500)
    }

    /** Lo llama CapturaOverlay cuando Android no le entregó el mouse: usar CapturaActivity. */
    fun overlayFallo() {
        if (esperandoCaptura && corriendo) abrirActividad()
    }

    /** Deja a la vista (en la notificación y en la app) por qué no pasó el puntero. */
    fun fallaCaptura(motivo: String) {
        estado(motivo)
    }

    /** Lo llama CapturaActivity cuando ya tiene el mouse. */
    fun capturaAbierta() {
        esperandoCaptura = false
    }

    /** El puntero salió del celular por el borde: cerrar la captura. */
    private fun volvioDelCelular() {
        CapturaOverlay.cerrarSiAbierta(false)
        CapturaActivity.cerrarSiAbierta(false)
        pausarFranja()
    }

    /** Lo llama CapturaActivity al cerrarse, por el motivo que sea. */
    fun capturaCerrada() {
        esperandoCaptura = false
        pausarFranja()
        if (conectado && !pausado) estado("Conectado: llevá el puntero al borde " + (if (ajustes.lado == 0) "derecho" else "izquierdo"))
    }

    /**
     * Al volver, el puntero de la tablet reaparece pegado al borde: se saca la franja
     * un momento para que no salte de nuevo al celular.
     */
    private fun pausarFranja() {
        quitarFranja()
        bloqueadaHasta = SystemClock.uptimeMillis() + 1000
        main.postDelayed({ mostrarFranja() }, 1000)
    }

    // ---------------------------------------------------------------- notificación

    private fun crearCanal() {
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel(CANAL, "Puente activo", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notificacion(texto: String): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val detener = PendingIntent.getService(
            this, 1, Intent(this, EmisorService::class.java).setAction(DETENER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("Puente")
            .setContentText(texto)
            .setContentIntent(abrir)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Detener", detener).build())
            .build()
    }
}

// ------------------------------------------------------------------ captura sin pantalla nueva

/**
 * TABLET. Igual que CapturaActivity (atrapa el mouse y el teclado y los manda al celular),
 * pero como ventana superpuesta del servicio en vez de pantalla nueva.
 *
 * Por qué: al abrir una pantalla nueva, Android manda la app que estaba abajo a segundo plano
 * y YouTube maximizado se minimiza solo. Con una ventana superpuesta la app de abajo sigue
 * en primer plano y no se entera.
 *
 * Si Android no le entrega el mouse en 1,5 segundos, avisa al servicio y éste usa
 * CapturaActivity como respaldo (el método de la versión 1.2).
 */
class CapturaOverlay private constructor(private val srv: EmisorService) {

    companion object {
        @Volatile var actual: CapturaOverlay? = null

        /** Devuelve false si no se pudo mostrar la ventana (el servicio usa el respaldo). */
        fun abrir(srv: EmisorService): Boolean {
            if (actual != null) return true
            if (!Settings.canDrawOverlays(srv)) return false
            return try {
                CapturaOverlay(srv).mostrar()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun cerrarSiAbierta(avisar: Boolean) {
            actual?.cerrar(avisar)
        }

        private val ESPECIALES = setOf(
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_INSERT
        )
        private val DEL_SISTEMA = setOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER
        )
        private const val META_UTIL = KeyEvent.META_CTRL_MASK or KeyEvent.META_SHIFT_MASK or
            KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm: WindowManager = srv.getSystemService(WindowManager::class.java)!!
    private val vista = Vista(srv)
    private var capturado = false
    private var cerrando = false
    private var botones = 0
    private var acento = 0
    // Para touchpads (dan posición absoluta en vez de movimiento)
    private var tpX = Float.NaN
    private var tpY = Float.NaN

    /** La ventana en sí: recibe el foco, pide el mouse y atrapa el teclado. */
    private inner class Vista(ctx: Context) : FrameLayout(ctx) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus && !cerrando) {
                requestFocus()
                requestPointerCapture()
            }
        }

        override fun onPointerCaptureChange(hasCapture: Boolean) {
            super.onPointerCaptureChange(hasCapture)
            if (hasCapture) {
                capturado = true
                srv.capturaAbierta()
            } else if (capturado && !cerrando) {
                cerrar(true)
            }
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            return if (teclado(event)) true else super.dispatchKeyEvent(event)
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean = true
    }

    private fun mostrar() {
        vista.isFocusable = true
        vista.isFocusableInTouchMode = true
        vista.setBackgroundColor(Color.TRANSPARENT)

        val aviso = TextView(srv)
        aviso.text = "⇄  Mouse y teclado en el celular  ·  tocá la tablet para volver"
        aviso.setTextColor(Color.WHITE)
        aviso.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        val pad = (8 * srv.resources.displayMetrics.density).toInt()
        aviso.setPadding(pad * 2, pad, pad * 2, pad)
        aviso.setBackgroundColor(0xCC101418.toInt())
        val lpAviso = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        )
        lpAviso.topMargin = pad * 4
        vista.addView(aviso, lpAviso)

        vista.setOnCapturedPointerListener { _, e -> puntero(e); true }
        vista.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) cerrar(true)
            true
        }

        val lpVentana = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Con foco (para recibir mouse y teclado) pero sin tocar el teclado en pantalla.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT
        )
        lpVentana.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lpVentana.fitInsetsTypes = 0
        wm.addView(vista, lpVentana)
        actual = this

        // No depender solo del aviso de foco: pedir el foco y el mouse enseguida y otra vez a los 0,5 s.
        val pedir = Runnable {
            if (!capturado && !cerrando) {
                vista.requestFocus()
                vista.requestPointerCapture()
            }
        }
        main.post(pedir)
        main.postDelayed(pedir, 500)

        // Si en 1,5 segundos Android no entregó el mouse a esta ventana, se usa el respaldo.
        main.postDelayed({ if (!capturado && !cerrando) fallar() }, 1500)
    }

    private fun quitar() {
        try { wm.removeView(vista) } catch (_: Exception) { }
    }

    /** Cierre normal (volver a la tablet). Igual que CapturaActivity.cerrar. */
    fun cerrar(avisar: Boolean) {
        if (cerrando) return
        cerrando = true
        main.removeCallbacksAndMessages(null)
        if (avisar) srv.enviar(msg(Protocolo.SOLTAR))
        try { vista.releasePointerCapture() } catch (_: Exception) { }
        quitar()
        if (actual === this) actual = null
        srv.capturaCerrada()
    }

    /** Android no entregó el mouse a la ventana: se la quita y el servicio abre CapturaActivity. */
    private fun fallar() {
        if (cerrando) return
        cerrando = true
        main.removeCallbacksAndMessages(null)
        try { vista.releasePointerCapture() } catch (_: Exception) { }
        quitar()
        if (actual === this) actual = null
        srv.overlayFallo()
    }

    private fun enviar(m: ByteArray) {
        srv.enviar(m)
    }

    // ---------------------------------------------------------------- mouse

    private fun puntero(e: MotionEvent) {
        if (cerrando) return
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                if (e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
                    var dx = 0f
                    var dy = 0f
                    for (h in 0 until e.historySize) {
                        dx += e.getHistoricalX(h)
                        dy += e.getHistoricalY(h)
                    }
                    dx += e.x
                    dy += e.y
                    if (dx != 0f || dy != 0f) {
                        enviar(msg(Protocolo.MOVER) { it.writeFloat(dx); it.writeFloat(dy) })
                    }
                } else if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
                    if (!tpX.isNaN()) {
                        val dx = e.x - tpX
                        val dy = e.y - tpY
                        if (dx != 0f || dy != 0f) {
                            enviar(msg(Protocolo.MOVER) { it.writeFloat(dx); it.writeFloat(dy) })
                        }
                    }
                    tpX = e.x
                    tpY = e.y
                }
            }
            MotionEvent.ACTION_DOWN -> { tpX = e.x; tpY = e.y }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { tpX = Float.NaN; tpY = Float.NaN }
            MotionEvent.ACTION_SCROLL -> {
                val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (v != 0f || h != 0f) enviar(msg(Protocolo.RUEDA) { it.writeFloat(v); it.writeFloat(h) })
            }
        }
        val b = e.buttonState
        if (b != botones) {
            revisarBoton(b, MotionEvent.BUTTON_PRIMARY, Protocolo.BOTON_IZQ)
            revisarBoton(b, MotionEvent.BUTTON_SECONDARY, Protocolo.BOTON_DER)
            revisarBoton(b, MotionEvent.BUTTON_TERTIARY, Protocolo.BOTON_MEDIO)
            revisarBoton(b, MotionEvent.BUTTON_BACK, Protocolo.BOTON_ATRAS)
            revisarBoton(b, MotionEvent.BUTTON_FORWARD, Protocolo.BOTON_ADELANTE)
            botones = b
        }
    }

    private fun revisarBoton(estado: Int, mascara: Int, codigo: Int) {
        val antes = botones and mascara != 0
        val ahora = estado and mascara != 0
        if (antes != ahora) enviar(msg(Protocolo.BOTON) { it.writeInt(codigo); it.writeBoolean(ahora) })
    }

    // ---------------------------------------------------------------- teclado

    /** true = la tecla se manejó acá; false = que la maneje el sistema (volumen, encendido). */
    private fun teclado(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (k in DEL_SISTEMA) return false
        if (e.action != KeyEvent.ACTION_DOWN || cerrando) return true
        if (k == KeyEvent.KEYCODE_Q && e.isCtrlPressed && e.isAltPressed) {
            cerrar(true)
            return true
        }
        if (KeyEvent.isModifierKey(k)) return true
        val meta = e.metaState and META_UTIL

        if (k in ESPECIALES || e.isCtrlPressed || e.isMetaPressed) {
            acento = 0
            enviar(msg(Protocolo.TECLA) { it.writeInt(k); it.writeInt(meta) })
            return true
        }
        val u = e.getUnicodeChar(e.metaState)
        if (u == 0) {
            enviar(msg(Protocolo.TECLA) { it.writeInt(k); it.writeInt(meta) })
            return true
        }
        if (u and KeyCharacterMap.COMBINING_ACCENT != 0) {
            // Tecla de acento (tilde, diéresis…): se combina con la próxima letra.
            val a = u and KeyCharacterMap.COMBINING_ACCENT_MASK
            if (acento != 0) mandarTexto(String(Character.toChars(acento)))
            acento = a
            return true
        }
        val txt = if (acento != 0) {
            val combinado = KeyEvent.getDeadChar(acento, u)
            val r = if (combinado != 0) String(Character.toChars(combinado))
            else String(Character.toChars(acento)) + String(Character.toChars(u))
            acento = 0
            r
        } else {
            String(Character.toChars(u))
        }
        mandarTexto(txt)
        return true
    }

    private fun mandarTexto(t: String) {
        enviar(msg(Protocolo.TEXTO) { it.writeUTF(t) })
    }
}
