package tv.kazumi

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

// The local link is ASCII and at most 51 bytes. QR version 3-L has a single block
// of 55 data and 15 parity bytes. A four-module quiet zone surrounds the symbol.
internal object LanQr {
    private const val SIZE = 29
    private const val DATA = 55
    private const val ECC = 15
    private const val BORDER = 4

    private fun multiply(a: Int, b: Int): Int {
        var result = 0
        var x = a
        for (bit in 0..7) {
            if (b and (1 shl bit) != 0) result = result xor x
            x = (x shl 1) xor if (x >= 128) 0x11d else 0
        }
        return result
    }

    private fun encode(link: String): IntArray {
        require(link.length <= 53 && link.all { it.code < 128 })
        val data = IntArray(DATA + ECC)
        data[0] = 0x40 or (link.length shr 4)
        data[1] = (link.length and 15) shl 4
        link.forEachIndexed { i, c ->
            data[i + 1] = data[i + 1] or (c.code shr 4)
            data[i + 2] = (c.code and 15) shl 4
        }
        for (i in link.length + 2 until DATA) data[i] = if ((i - link.length) % 2 == 0) 0xec else 0x11
        val generator = IntArray(ECC + 1)
        generator[0] = 1
        var root = 1
        for (degree in 1..ECC) {
            for (j in degree downTo 1) generator[j] = generator[j] xor multiply(generator[j - 1], root)
            root = multiply(root, 2)
        }
        val work = data.copyOf()
        for (i in 0 until DATA) {
            val factor = work[i]
            for (j in 0..ECC) work[i + j] = work[i + j] xor multiply(generator[j], factor)
        }
        work.copyInto(data, DATA, DATA)
        return data
    }

    fun matrix(link: String): Array<IntArray> {
        val data = encode(link)
        val cells = Array(SIZE) { IntArray(SIZE) { -1 } }
        fun finder(x: Int, y: Int) {
            for (j in -4..4) for (i in -4..4) {
                if (x + i !in 0 until SIZE || y + j !in 0 until SIZE) continue
                val d = maxOf(abs(i), abs(j))
                cells[y + j][x + i] = if (d == 2 || d == 4) 0 else 1
            }
        }
        finder(3, 3)
        finder(SIZE - 4, 3)
        finder(3, SIZE - 4)
        for (i in 8 until SIZE - 8) {
            cells[i][6] = 1 - i % 2
            cells[6][i] = 1 - i % 2
        }
        for (y in -2..2) for (x in -2..2)
            cells[22 + y][22 + x] = if (maxOf(abs(y), abs(x)) == 1) 0 else 1

        // Format information for error correction level L and mask 0.
        for (i in 0..14) {
            val v = (0x77c4 shr i) and 1
            when {
                i < 6 -> cells[i][8] = v
                i < 8 -> cells[i + 1][8] = v
                i == 8 -> cells[8][7] = v
                else -> cells[8][14 - i] = v
            }
            if (i < 8) cells[8][SIZE - 1 - i] = v else cells[SIZE - 15 + i][8] = v
        }
        cells[SIZE - 8][8] = 1
        var bit = 0
        var right = SIZE - 1
        var up = true
        while (right > 0) {
            if (right == 6) right--
            for (row in 0 until SIZE) {
                val y = if (up) SIZE - 1 - row else row
                for (x in right downTo right - 1) {
                    if (cells[y][x] >= 0) continue
                    val value = ((data.getOrNull(bit / 8) ?: 0) shr (7 - bit % 8)) and 1
                    cells[y][x] = value xor (1 - (x + y) % 2)
                    bit++
                }
            }
            right -= 2
            up = !up
        }
        return cells
    }

    fun bitmap(link: String): Bitmap {
        val cells = matrix(link)
        val width = SIZE + BORDER * 2
        val pixels = IntArray(width * width) { Color.WHITE }
        for (y in cells.indices) for (x in cells[y].indices)
            if (cells[y][x] == 1) pixels[(y + BORDER) * width + x + BORDER] = Color.BLACK
        return Bitmap.createBitmap(pixels, width, width, Bitmap.Config.RGB_565)
    }
}
