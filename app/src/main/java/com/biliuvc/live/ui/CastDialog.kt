package com.biliuvc.live.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import com.biliuvc.live.cast.CastServer
import com.biliuvc.live.cast.Dlna
import com.biliuvc.live.databinding.DialogCastBinding
import java.util.concurrent.Executors

internal class CastDialog(private val activity: Activity, private val server: CastServer) {
    private val views = DialogCastBinding.inflate(activity.layoutInflater)
    private val dialog = Dialog(activity)
    private val dlna = Dlna(server.address)
    private val worker = Executors.newSingleThreadExecutor()

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(views.root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener { worker.shutdownNow() }
        views.qr.setImageBitmap(QrCodeUtil.generate(server.hlsUrl))
        views.url.text = server.hlsUrl
        views.copyHls.setOnClickListener { copy(server.hlsUrl) }
        views.copyTs.setOnClickListener { copy(server.transportUrl) }
        views.findDevices.setOnClickListener { discover() }
        views.close.setOnClickListener { dismiss() }
        dialog.show()
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun dismiss() = dialog.dismiss()

    private fun copy(url: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("BiliUVC", url))
        views.status.text = "播放地址已复制"
    }

    private fun discover() {
        views.devices.removeAllViews()
        views.findDevices.isEnabled = false
        views.status.text = "正在搜索同一局域网的电视…"
        worker.execute {
            val result = runCatching { dlna.discover() }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                views.findDevices.isEnabled = true
                val devices = result.getOrNull()
                views.status.text = when {
                    devices == null -> "搜索失败，请检查网络后重试"
                    devices.isEmpty() -> "未发现设备，请开启电视的 DLNA 接收功能"
                    else -> "选择设备开始播放"
                }
                devices?.forEach { device ->
                    val button = Button(activity).apply {
                        text = device.name
                        isAllCaps = false
                        setOnClickListener {
                            views.status.text = "正在连接 ${device.name}…"
                            views.findDevices.isEnabled = false
                            views.devices.removeAllViews()
                            worker.execute {
                                val sent = runCatching { dlna.play(device, server.transportUrl) }
                                activity.runOnUiThread {
                                    if (dialog.isShowing) {
                                        views.findDevices.isEnabled = true
                                        views.status.text = if (sent.isSuccess) "已向 ${device.name} 发送播放请求"
                                            else "设备未接受播放请求，可改用 HLS 地址"
                                    }
                                }
                            }
                        }
                    }
                    views.devices.addView(button)
                }
            }
        }
    }
}
