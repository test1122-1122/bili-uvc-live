package com.biliuvc.live.capture

import java.nio.ByteBuffer

/** 在编码线程复用一行色度缓冲，将 UVC 的 NV21 转为编码器需要的 NV12。 */
internal class Nv12InputWriter(width: Int, height: Int) {
    private val ySize = width * height
    private val frameSize = ySize + ySize / 2
    private val chromaRow = ByteArray(width)

    fun write(destination: ByteBuffer, nv21: ByteArray) {
        require(nv21.size >= frameSize && destination.capacity() >= frameSize)
        destination.clear()
        destination.put(nv21, 0, ySize)
        var rowStart = ySize
        while (rowStart < frameSize) {
            var col = 0
            while (col < chromaRow.size) {
                chromaRow[col] = nv21[rowStart + col + 1]
                chromaRow[col + 1] = nv21[rowStart + col]
                col += 2
            }
            destination.put(chromaRow)
            rowStart += chromaRow.size
        }
    }
}
