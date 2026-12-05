package com.garaj.sinema

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer

/**
 * Android Auto'nun verdiği çizim yüzeyine bir sanal ekran açar ve oynatıcıyı orada gösterir.
 * Oturum boyunca tek bir tane vardır; menüde gezinirken oynatma sürer.
 */
class CarDisplay(private val carContext: CarContext) : SurfaceCallback {
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: PlayerPresentation? = null

    fun attach() {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        current = this
    }

    companion object {
        /** Web sayfalarının göreceği genişlik (CSS px): tablet. */
        const val WEB_WIDTH = 820
        @Volatile var current: CarDisplay? = null
    }

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        release()
        surfaceW = container.width
        surfaceH = container.height
        val dm = carContext.getSystemService(DisplayManager::class.java)
        // Yoğunluğu ekran genişliğine göre ayarla: sayfalar kendini ~820 px genişliğinde bir
        // tablette sansın (768+ tablet düzeni). Düşük yoğunlukta bilgisayar sitesi açılıyordu.
        val base = if (container.dpi > 0) container.dpi else 160
        val dpi = maxOf(base, container.width * 160 / WEB_WIDTH)
        android.util.Log.i("GarajDisplay", "yüzey ${container.width}x${container.height} dpi=$base → $dpi")
        val vd = dm.createVirtualDisplay(
            "GarajSinema", container.width, container.height, dpi, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        virtualDisplay = vd
        presentation = PlayerPresentation(carContext, vd.display).also { p ->
            visible?.let { p.setVisibleArea(it) }
            p.show()
        }
    }

    private var visible: Rect? = null
    private var surfaceW = 0
    private var surfaceH = 0

    /** Ekranın kartlarla örtülmeyen kısmı; video buraya sığdırılır. */
    // Sol/üst kenar düğmeler ve bilgi kartı yüzünden içeri kayar; onlar videonun üstünde
    // yarı saydam durabilir. Önemli olan sağ kenar: bölünmüş ekranda sağdaki kart orada başlar.
    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (surfaceW <= 0 || visibleArea.right < surfaceW / 2) return
        val r = Rect(0, 0, visibleArea.right, surfaceH)
        if (r == visible) return
        visible = r
        presentation?.setVisibleArea(r)
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = release()

    // Araba ekranına dokunma: yalnızca yedek web görünümünde işe yarar.
    override fun onClick(x: Float, y: Float) {
        android.util.Log.d("GarajTouch", "click $x,$y")
        // Web sayfasında dokunma sayfaya, videoda oynatıcı arayüzüne gider.
        presentation?.click(x, y)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        android.util.Log.d("GarajTouch", "scroll $distanceX,$distanceY")
        presentation?.scroll(distanceX, distanceY)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        android.util.Log.d("GarajTouch", "fling $velocityX,$velocityY")
        presentation?.fling(velocityX, velocityY)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        android.util.Log.d("GarajTouch", "scale $scaleFactor")
        presentation?.zoom(scaleFactor)
    }

    /**
     * Başka bir uygulamayı (ör. YouTube) bu araba ekranında açmayı dener.
     * Android, sahibi bizim olan sanal ekrana başka uygulamaların penceresini
     * genelde açtırmaz; sonucu dönen mesajda bildirir.
     */
    fun launchApp(pkg: String): String? {
        val id = virtualDisplay?.display?.displayId ?: return "Araba ekranı hazır değil"
        val intent = carContext.packageManager.getLaunchIntentForPackage(pkg) ?: return "$pkg yüklü değil"
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(id)
        return try {
            carContext.applicationContext.startActivity(intent, opts.toBundle())
            android.util.Log.i("GarajDisplay", "launchApp $pkg on display $id: başlatıldı")
            null
        } catch (e: Exception) {
            android.util.Log.w("GarajDisplay", "launchApp $pkg on display $id reddedildi", e)
            e.message ?: e.javaClass.simpleName
        }
    }

    fun release() {
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
    }
}
