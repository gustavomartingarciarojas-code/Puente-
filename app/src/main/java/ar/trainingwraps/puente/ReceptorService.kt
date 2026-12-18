package ar.trainingwraps.puente

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import ar.trainingwraps.puente.Protocolo.msg
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * CELULAR. Servicio de accesibilidad que recibe el mouse y el teclado de la tablet:
 * dibuja un puntero, convierte los clics en toques y escribe en el campo de texto activo.
 */
class ReceptorService : AccessibilityService() {

    companion object {
        @Volatile var activo: ReceptorService? = null
        @Volatile var estado: String = "Apagado (falta activarlo en Accesibilidad)"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ajustes: Ajustes
    private lateinit var wm: WindowManager

    @Volatile private var servidor: ServerSocket? = null
    @Volatile private var conexion: Conexion? = null
    private var nsd: NsdManager? = null
    private var registroNsd: NsdManager.RegistrationListener? = null
    private var cursor: CursorView? = null

    // Pantalla apagada = pausa: no se manda ni se espera ningún latido, así el celular duerme.
    @Volatile private var pausado = false
    private var receptorPantalla: BroadcastReceiver? = null

    // Puntero
    private var x = 0f
    private var y = 0f
    private var ancho = 1
    private var alto = 1
    private var enControl = false
    private var desdeEntrada = 0L
    private var empuje = 0f
    private var lado = 0
    private var sens = 1.6f

    // Botón izquierdo: se graba el recorrido y se ejecuta como toque o arrastre al soltar
    private var apretado = false
    private var tApretado = 0L
    // true: arrastre con el botón derecho (deslizar la pantalla); false: botón izquierdo (seleccionar)
    private var deslizar = false
    private val recorrido = ArrayList<FloatArray>()

    // Doble clic = seleccionar palabra (como en la PC)
    private var ultimoToqueT = 0L
    private var ultimoToqueX = 0f
    private var ultimoToqueY = 0f

    // Rueda
    private var ruedaV = 0f
    private var ruedaH = 0f
    private var ruedaOcupada = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        activo = this
        ajustes = Ajustes(this)
        wm = getSystemService(WindowManager::class.java)!!
        crearCursor()
        pausado = !getSystemService(PowerManager::class.java)!!.isInteractive
        escucharPantalla()
        arrancarServidor()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        try { receptorPantalla?.let { unregisterReceiver(it) } } catch (_: Exception) { }
        receptorPantalla = null
        apagar()
        if (activo === this) activo = null
        estado = "Apagado (falta activarlo en Accesibilidad)"
        super.onDestroy()
    }

    private fun estado(s: String) {
        estado = s
    }

    // ---------------------------------------------------------------- pantalla (ahorro de batería)

    private fun escucharPantalla() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, i: Intent?) {
                when (i?.action) {
                    Intent.ACTION_SCREEN_OFF -> pausar()
                    Intent.ACTION_SCREEN_ON -> reanudar()
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            registerReceiver(r, f, Context.RECEIVER_EXPORTED)
            receptorPantalla = r
        } catch (_: Exception) {
        }
    }

    /** Pantalla apagada: la conexión queda abierta pero callada (cero tráfico). */
    private fun pausar() {
        if (pausado) return
        pausado = true
        salir(false)
        conexion?.let {
            it.tiempoLimite(0)
            it.enviar(msg(Protocolo.PAUSA))
        }
        estado("En pausa: pantalla apagada (sin consumo)")
    }

    /** Pantalla prendida: vuelven los latidos y el control de conexión colgada. */
    private fun reanudar() {
        if (!pausado) return
        pausado = false
        val c = conexion
        if (c != null) {
            c.tiempoLimite(15000)
            c.enviar(msg(Protocolo.SIGUE))
            estado("Conectado con la tablet")
        } else {
            estado("Esperando a la tablet")
        }
    }

    // ---------------------------------------------------------------- red

    private fun arrancarServidor() {
        val t = Thread {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(Protocolo.PUERTO))
                servidor = ss
                main.post { registrarNsd(ss.localPort) }
                estado("Esperando a la tablet")
                while (!ss.isClosed) {
                    val s = ss.accept()
                    val h = Thread { atender(s) }
                    h.isDaemon = true
                    h.name = "puente-cliente"
                    h.start()
                }
            } catch (e: Exception) {
                if (activo === this) estado("Error de red: ${e.message}")
            }
        }
        t.isDaemon = true
        t.name = "puente-servidor"
        t.start()
    }

    private fun atender(s: Socket) {
        val c = try { Conexion(s) } catch (_: Exception) { return }
        try {
            s.soTimeout = 15000 // la tablet manda PING cada 4 s
            val ent = c.entrada
            if (ent.readByte() != Protocolo.HOLA || ent.readInt() != Protocolo.MAGIA) {
                c.cerrar(); return
            }
            val version = ent.readInt()
            val pin = ent.readUTF()
            val ladoRemoto = ent.readByte().toInt()
            val sensRemota = ent.readFloat()
            if (version != Protocolo.VERSION) {
                c.enviar(msg(Protocolo.ERROR) { it.writeUTF("Versiones distintas: actualizá Puente en los dos equipos") })
                Thread.sleep(300); c.cerrar(); return
            }
            if (pin != ajustes.pinPropio) {
                c.enviar(msg(Protocolo.ERROR) { it.writeUTF("PIN incorrecto: revisá el que muestra el celular") })
                Thread.sleep(300); c.cerrar(); return
            }
            main.post {
                lado = ladoRemoto
                sens = sensRemota
                medirPantalla()
            }
            // OK siempre primero: la tablet lo espera antes que cualquier otro mensaje.
            c.enviar(msg(Protocolo.OK) { it.writeInt(ancho); it.writeInt(alto) })
            // Una sola tablet a la vez: la nueva reemplaza a la anterior.
            conexion?.cerrar()
            conexion = c
            if (pausado) {
                s.soTimeout = 0
                c.enviar(msg(Protocolo.PAUSA))
                estado("En pausa: pantalla apagada (sin consumo)")
            } else {
                estado("Conectado con la tablet")
            }

            // Latido hacia la tablet (solo con la pantalla prendida): así detecta si la conexión se colgó.
            val latido = Thread {
                while (c.abierta) {
                    if (!pausado) c.enviar(msg(Protocolo.PING))
                    try { Thread.sleep(4000) } catch (_: InterruptedException) { }
                }
            }
            latido.isDaemon = true
            latido.name = "puente-latido"
            latido.start()

            while (c.abierta) {
                // En pausa no llegan latidos: que se venza el tiempo no significa que se cortó.
                val tipo = try { ent.readByte() } catch (e: SocketTimeoutException) {
                    if (pausado) continue else throw e
                }
                when (tipo) {
                    Protocolo.ENTRAR -> { val f = ent.readFloat(); main.post { entrar(f) } }
                    Protocolo.MOVER -> { val dx = ent.readFloat(); val dy = ent.readFloat(); main.post { mover(dx, dy) } }
                    Protocolo.BOTON -> { val b = ent.readInt(); val d = ent.readBoolean(); main.post { boton(b, d) } }
                    Protocolo.RUEDA -> { val v = ent.readFloat(); val h = ent.readFloat(); main.post { rueda(v, h) } }
                    Protocolo.TECLA -> { val k = ent.readInt(); val m = ent.readInt(); main.post { tecla(k, m) } }
                    Protocolo.TEXTO -> { val t = ent.readUTF(); main.post { texto(t) } }
                    Protocolo.SOLTAR -> main.post { salir(false) }
                    Protocolo.PING -> {}
                    else -> throw IOException("Mensaje desconocido")
                }
            }
        } catch (_: Exception) {
        }
        c.cerrar()
        if (conexion === c) {
            conexion = null
            main.post { salir(false) }
            estado(if (pausado) "En pausa: pantalla apagada (sin consumo)" else "Esperando a la tablet")
        }
    }

    private fun registrarNsd(puerto: Int) {
        try {
            val info = NsdServiceInfo().apply {
                serviceName = "Puente ${Build.MODEL}"
                serviceType = Protocolo.TIPO_NSD
                port = puerto
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) {}
                override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
            }
            val m = getSystemService(NsdManager::class.java)!!
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            nsd = m
            registroNsd = l
        } catch (_: Exception) {
        }
    }

    private fun apagar() {
        try { registroNsd?.let { nsd?.unregisterService(it) } } catch (_: Exception) { }
        registroNsd = null
        conexion?.cerrar()
        conexion = null
        try { servidor?.close() } catch (_: Exception) { }
        servidor = null
        try { cursor?.let { wm.removeView(it) } } catch (_: Exception) { }
        cursor = null
    }

    // ---------------------------------------------------------------- puntero

    private fun crearCursor() {
        val v = CursorView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.fitInsetsTypes = 0
        try {
            wm.addView(v, lp)
            cursor = v
        } catch (_: Exception) {
        }
    }

    private fun medirPantalla() {
        val d = getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        @Suppress("DEPRECATION")
        d.getRealSize(p)
        ancho = max(1, p.x)
        alto = max(1, p.y)
    }

    private fun entrar(f: Float) {
        if (pausado) return // pantalla apagada: la tablet cierra la captura al recibir PAUSA
        medirPantalla()
        enControl = true
        desdeEntrada = SystemClock.uptimeMillis()
        empuje = 0f
        apretado = false
        recorrido.clear()
        y = (f * alto).coerceIn(0f, alto - 1f)
        x = if (lado == 0) 0f else ancho - 1f
        cursor?.mostrar(x, y)
        estado("Usando el celular")
    }

    private fun mover(dx: Float, dy: Float) {
        if (!enControl) return
        var nx = x + dx * sens
        y = (y + dy * sens).coerceIn(0f, alto - 1f)

        // Volver a la tablet: empujar contra el borde que da a la tablet.
        val borde = if (lado == 0) 0f else ancho - 1f
        val afuera = if (lado == 0) -nx else nx - borde
        if (afuera > 0f) {
            nx = borde
            if (!apretado && SystemClock.uptimeMillis() - desdeEntrada > 300) {
                empuje += afuera
                if (empuje > 30f) { x = nx; salir(true); return }
            }
        } else {
            empuje = 0f
        }
        x = nx.coerceIn(0f, ancho - 1f)
        if (apretado) recorrido.add(floatArrayOf(x, y, (SystemClock.uptimeMillis() - tApretado).toFloat()))
        cursor?.mover(x, y)
    }

    private fun salir(avisar: Boolean) {
        if (!enControl) return
        enControl = false
        apretado = false
        recorrido.clear()
        cursor?.ocultar()
        if (avisar) {
            val f = y / alto
            conexion?.enviar(msg(Protocolo.SALIR) { it.writeFloat(f) })
        }
        if (conexion != null) estado("Conectado con la tablet")
    }

    private fun boton(b: Int, abajo: Boolean) {
        if (!enControl) return
        when (b) {
            Protocolo.BOTON_IZQ, Protocolo.BOTON_DER -> {
                if (abajo) {
                    apretado = true
                    deslizar = b == Protocolo.BOTON_DER
                    tApretado = SystemClock.uptimeMillis()
                    recorrido.clear()
                    recorrido.add(floatArrayOf(x, y, 0f))
                    cursor?.apretar(true)
                } else if (apretado) {
                    apretado = false
                    cursor?.apretar(false)
                    soltarIzquierdo()
                }
            }
            Protocolo.BOTON_ATRAS -> if (abajo) performGlobalAction(GLOBAL_ACTION_BACK)
            Protocolo.BOTON_MEDIO -> if (abajo) performGlobalAction(GLOBAL_ACTION_HOME)
            Protocolo.BOTON_ADELANTE -> if (abajo) performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }

    /**
     * v1.8, como en la PC:
     * Izquierdo: clic = toque; doble clic = seleccionar la palabra; clic largo sin mover = mantener;
     * arrastrar = seleccionar texto (Puente agrega el "mantener apretado" que Android necesita).
     * Derecho: clic = menú (mantener apretado), como en la PC; arrastrar = deslizar la pantalla.
     * Atrás: tecla Esc o el botón lateral del mouse. La rueda desplaza.
     */
    private fun soltarIzquierdo() {
        if (recorrido.isEmpty()) return
        val dur = SystemClock.uptimeMillis() - tApretado
        val p0 = recorrido[0]
        var dist = 0f
        for (p in recorrido) dist = max(dist, hypot(p[0] - p0[0], p[1] - p0[1]))

        // El mouse siempre tiembla un poco al hacer clic. Si el movimiento es chico (o el clic fue rápido),
        // es un toque en el punto donde se apretó, no un arrastre: así no se pierden clics ni dobles clics.
        val margen = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val esToque = dist < margen || (dur < 250 && dist < margen * 3)

        if (esToque && deslizar) {
            // Clic derecho = como en la PC: abre el menú de lo que está debajo.
            // En Android eso es mantener apretado (sobre texto, además, lo selecciona).
            recorrido.clear()
            val path = Path()
            path.moveTo(p0[0], p0[1])
            gesto(GestureDescription.StrokeDescription(path, 0, 700L), null)
            return
        }

        if (esToque) {
            recorrido.clear()
            val ahora = SystemClock.uptimeMillis()
            val doble = dur < 450 && ahora - ultimoToqueT < 500 &&
                hypot(p0[0] - ultimoToqueX, p0[1] - ultimoToqueY) < margen * 3
            ultimoToqueT = if (doble) 0L else ahora
            ultimoToqueX = p0[0]; ultimoToqueY = p0[1]
            val path = Path()
            path.moveTo(p0[0], p0[1])
            // Doble clic: mantener apretado sobre la palabra, que en Android la selecciona.
            val duracion = when {
                doble -> 700L
                dur < 450 -> 40L
                else -> dur.coerceIn(500L, 3000L)
            }
            gesto(GestureDescription.StrokeDescription(path, 0, duracion), null)
            return
        }

        val paso = max(1, recorrido.size / 60)
        val trazo = Path()
        trazo.moveTo(p0[0], p0[1])
        var i = paso
        while (i < recorrido.size) {
            trazo.lineTo(recorrido[i][0], recorrido[i][1])
            i += paso
        }
        val u = recorrido[recorrido.size - 1]
        trazo.lineTo(u[0], u[1])
        recorrido.clear()

        if (!deslizar) {
            // Seleccionar: primero mantener apretado en el punto de inicio (Android marca la palabra)
            // y, sin soltar, arrastrar hasta el final para estirar la selección.
            val mantener = Path()
            mantener.moveTo(p0[0], p0[1])
            val primero = GestureDescription.StrokeDescription(mantener, 0, 650L, true)
            val mover = dur.coerceIn(300L, 2000L)
            gesto(primero) {
                try {
                    gesto(primero.continueStroke(trazo, 0, mover, false), null)
                } catch (_: Exception) {
                }
            }
        } else {
            gesto(GestureDescription.StrokeDescription(trazo, 0, dur.coerceIn(80L, 4000L)), null)
        }
    }

    private fun gesto(trazo: GestureDescription.StrokeDescription, alTerminar: (() -> Unit)?) {
        val g = GestureDescription.Builder().addStroke(trazo).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { alTerminar?.invoke() }
            override fun onCancelled(gestureDescription: GestureDescription?) { alTerminar?.invoke() }
        }, main)
        if (!ok) alTerminar?.invoke()
    }

    private fun rueda(v: Float, h: Float) {
        if (!enControl) return
        ruedaV += v
        ruedaH += h
        if (!ruedaOcupada) despacharRueda()
    }

    /** La rueda se traduce en un deslizamiento corto del dedo, centrado en el puntero. */
    private fun despacharRueda() {
        if (ruedaV == 0f && ruedaH == 0f) return
        val paso = alto * 0.11f
        val dy = (ruedaV * paso).coerceIn(-alto * 0.55f, alto * 0.55f)
        val dx = (-ruedaH * paso).coerceIn(-ancho * 0.55f, ancho * 0.55f)
        ruedaV = 0f
        ruedaH = 0f
        // Lejos de los bordes de arriba y abajo para no abrir notificaciones ni ir al inicio.
        val minY = alto * 0.08f
        val maxY = alto * 0.92f
        val cx = x.coerceIn(abs(dx) / 2 + 2f, ancho - abs(dx) / 2 - 2f)
        val cy = y.coerceIn(minY + abs(dy) / 2, maxY - abs(dy) / 2)
        val path = Path()
        path.moveTo(cx - dx / 2, cy - dy / 2)
        path.lineTo(cx + dx / 2, cy + dy / 2)
        ruedaOcupada = true
        gesto(GestureDescription.StrokeDescription(path, 0, 220L)) {
            ruedaOcupada = false
            despacharRueda()
        }
    }

    // ---------------------------------------------------------------- teclado

    private fun campoActivo() = inputMethod?.currentInputConnection

    private fun texto(t: String) {
        if (!enControl) return
        campoActivo()?.commitText(t, 1, null)
    }

    private fun tecla(k: Int, meta: Int) {
        if (!enControl) return
        val ctrl = meta and KeyEvent.META_CTRL_ON != 0
        if (k == KeyEvent.KEYCODE_ESCAPE || k == KeyEvent.KEYCODE_BACK) { performGlobalAction(GLOBAL_ACTION_BACK); return }
        if (ctrl && atajo(k)) return
        val ic = campoActivo() ?: return
        // Enter sin Shift: si el campo tiene una acción propia (Enviar, Buscar, Ir), se ejecuta.
        val esEnter = k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (esEnter && meta and KeyEvent.META_SHIFT_ON == 0) {
            val info = inputMethod?.currentInputEditorInfo
            if (info != null) {
                val accion = info.imeOptions and EditorInfo.IME_MASK_ACTION
                val sinAccion = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
                if (!sinAccion && accion != EditorInfo.IME_ACTION_NONE &&
                    accion != EditorInfo.IME_ACTION_UNSPECIFIED
                ) {
                    ic.performEditorAction(accion)
                    return
                }
            }
        }
        // Se manda como tecla de un teclado físico (no virtual): así las apps de chat
        // tratan Enter como "enviar" y Shift + Enter como salto de línea.
        val t = SystemClock.uptimeMillis()
        val disp = tecladoFisico()
        val fuente = InputDevice.SOURCE_KEYBOARD
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, k, 0, meta, disp, 0, 0, fuente))
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, k, 0, meta, disp, 0, 0, fuente))
    }

    /**
     * v1.9 — Ctrl+A/C/X/V/Z/Y en cualquier lado, no solo en campos de texto:
     * 1) si hay un campo de texto activo, se le pide la acción directo;
     * 2) si no, se toca el botón del menú de selección de Android (Copiar, Cortar…);
     * 3) si no, se le pide la acción al elemento que tiene el foco.
     */
    private fun atajo(k: Int): Boolean {
        val idMenu = when (k) {
            KeyEvent.KEYCODE_A -> android.R.id.selectAll
            KeyEvent.KEYCODE_C -> android.R.id.copy
            KeyEvent.KEYCODE_X -> android.R.id.cut
            KeyEvent.KEYCODE_V -> android.R.id.paste
            KeyEvent.KEYCODE_Z -> android.R.id.undo
            KeyEvent.KEYCODE_Y -> android.R.id.redo
            else -> return false
        }
        val ic = campoActivo()
        if (ic != null) { ic.performContextMenuAction(idMenu); return true }

        val textos = when (k) {
            KeyEvent.KEYCODE_C -> listOf("copiar", "copy")
            KeyEvent.KEYCODE_X -> listOf("cortar", "cut")
            KeyEvent.KEYCODE_V -> listOf("pegar", "paste")
            KeyEvent.KEYCODE_A -> listOf("seleccionar todo", "select all")
            else -> emptyList()
        }
        if (textos.isNotEmpty() && tocarBotonDeMenu(textos)) return true

        val accion = when (k) {
            KeyEvent.KEYCODE_C -> AccessibilityNodeInfo.ACTION_COPY
            KeyEvent.KEYCODE_X -> AccessibilityNodeInfo.ACTION_CUT
            KeyEvent.KEYCODE_V -> AccessibilityNodeInfo.ACTION_PASTE
            else -> return false
        }
        return try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(accion) == true
        } catch (_: Exception) {
            false
        }
    }

    /** Busca en pantalla un botón con alguno de esos textos (el menú Copiar/Pegar) y lo toca. */
    private fun tocarBotonDeMenu(textos: List<String>): Boolean {
        val ventanas = try { windows } catch (_: Exception) { emptyList() }
        for (v in ventanas) {
            val raiz = try { v.root } catch (_: Exception) { null } ?: continue
            val cola = ArrayDeque<AccessibilityNodeInfo>()
            cola.add(raiz)
            var vistos = 0
            while (cola.isNotEmpty() && vistos < 4000) {
                val n = cola.removeFirst()
                vistos++
                val t = (n.text ?: n.contentDescription)?.toString()?.trim()?.lowercase()
                if (t != null && t in textos) {
                    var c: AccessibilityNodeInfo? = n
                    while (c != null && !c.isClickable) c = c.parent
                    if ((c ?: n).performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { cola.add(it) }
            }
        }
        return false
    }

    private var idTeclado: Int? = null

    /** Id de un dispositivo de teclado real del celular (si no hay, el teclado virtual). */
    private fun tecladoFisico(): Int {
        idTeclado?.let { return it }
        var id = KeyCharacterMap.VIRTUAL_KEYBOARD
        for (d in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(d) ?: continue
            if (!dev.isVirtual && dev.supportsSource(InputDevice.SOURCE_KEYBOARD)) {
                id = d
                if (dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) break
            }
        }
        idTeclado = id
        return id
    }
}
