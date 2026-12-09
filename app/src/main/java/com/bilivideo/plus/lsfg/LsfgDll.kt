package com.bilivideo.plus.lsfg

import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads PE RCDATA as data. No Windows executable code is loaded. */
internal object LsfgDll {
    private const val SPIRV_MAGIC = 0x07230203
    private const val PE_MAGIC = 0x4550
    private const val RESOURCE_DATA = 10
    private const val DIRECTORY_FLAG = Int.MIN_VALUE
    private const val HEADER_WORDS = 5
    const val MAX_BYTES = 32 * 1024 * 1024

    fun readBounded(input: InputStream): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            require(result.size() + count <= MAX_BYTES) { "文件超过 32 MB" }
            result.write(buffer, 0, count)
        }
        return result.toByteArray()
    }

    fun extract(dll: ByteArray, output: OutputStream) {
        val pe = PeResources(dll)
        val bundle = DataOutputStream(output)
        var totalBytes = 0
        for (id in (304..351) + (353..400)) {
            val shader = pe.read(id)
            totalBytes += 8 + shader.size
            require(totalBytes <= MAX_BYTES) { "着色器资源超过 32 MB" }
            normalizeBindings(shader, id)
            bundle.writeInt(id)
            bundle.writeInt(shader.size)
            bundle.write(shader)
        }
        bundle.flush()
    }

    private class PeResources(private val data: ByteArray) {
        private val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        private fun short(offset: Int) = bytes.getShort(offset).toInt() and 0xffff
        private fun int(offset: Int) = bytes.getInt(offset)

        private val sectionCount: Int
        private val sectionTable: Int
        private val resourceBase: Int
        private val resourceEnd: Int

        init {
            require(data.size in 256..MAX_BYTES && short(0) == 0x5a4d) { "文件不是 Windows PE DLL" }
            val coff = int(0x3c).also { require(it in 0..data.size - 24 && int(it) == PE_MAGIC) } + 4
            sectionCount = short(coff + 2)
            val optional = coff + 20
            sectionTable = optional + short(coff + 16)
            val directory = optional + when (short(optional)) {
                0x20b -> 112
                0x10b -> 96
                else -> error("无法识别 DLL 格式")
            }
            require(sectionCount in 1..96 && sectionTable <= data.size - sectionCount * 40)
            val extent = int(directory + 20)
            resourceBase = mapRva(int(directory + 16), extent)
            resourceEnd = resourceBase + extent
        }

        private fun mapRva(rva: Int, size: Int): Int {
            require(rva >= 0 && size > 0)
            for (index in 0 until sectionCount) {
                val header = sectionTable + 40 * index
                val offset = rva.toLong() - int(header + 12)
                val length = int(header + 16)
                val mapped = int(header + 20).toLong() + offset
                if (offset >= 0 && offset + size <= length && mapped >= 0 && mapped + size <= data.size) {
                    return mapped.toInt()
                }
            }
            error("DLL 资源超出有效区段")
        }

        private fun offset(relative: Int, size: Int): Int {
            require(relative >= 0 && relative.toLong() + size <= resourceEnd - resourceBase)
            return resourceBase + relative
        }

        private fun entry(directory: Int, id: Int? = null): Int {
            val start = offset(directory, 16)
            val count = short(start + 12) + short(start + 14)
            val entries = offset(directory + 16, count * 8)
            for (i in 0 until count) {
                val address = entries + i * 8
                val name = int(address)
                if (name >= 0 && (id == null || name == id)) return int(address + 4)
            }
            error("DLL 缺少所需资源 ${id ?: "语言目录"}")
        }

        private fun directory(parent: Int, id: Int): Int {
            val found = entry(parent, id)
            require(found < 0)
            return found and DIRECTORY_FLAG.inv()
        }

        fun read(id: Int): ByteArray {
            val languages = directory(directory(0, RESOURCE_DATA), id)
            val item = offset(entry(languages), 16)
            val size = int(item + 4)
            val start = mapRva(int(item), size)
            return data.copyOfRange(start, start + size)
        }
    }

    /** Framegen lays out descriptors by type and then by register index. */
    private fun normalizeBindings(shader: ByteArray, id: Int) {
        val words = ByteBuffer.wrap(shader).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        require(shader.size % 4 == 0 && words.capacity() >= HEADER_WORDS && words[0] == SPIRV_MAGIC) {
            "资源 $id 需要预编译的 Vulkan 着色器"
        }
        val descriptorTypes = HashMap<Int, Int>()
        val pointerTypes = HashMap<Int, Int>()
        val variables = HashMap<Int, Int>()
        val bindings = ArrayList<Int>()
        var offset = HEADER_WORDS
        while (offset < words.capacity()) {
            val instruction = words[offset]
            val count = instruction ushr 16
            require(count in 1..words.capacity() - offset)
            val opcode = instruction and 0xffff
            when (opcode) {
                25 -> if (count >= 9) descriptorTypes[words[offset + 1]] =
                    if (words[offset + 7] == 2) 3 else 2 // sampled or storage image
                26 -> if (count == 2) descriptorTypes[words[offset + 1]] = 1 // sampler
                30 -> if (count >= 2) descriptorTypes[words[offset + 1]] = 0 // uniform block
                32 -> if (count == 4) pointerTypes[words[offset + 1]] = words[offset + 3]
                59 -> if (count >= 4) variables[words[offset + 2]] = words[offset + 1]
                71 -> if (count == 4 && words[offset + 2] == 33) bindings.add(offset)
            }
            offset += count
        }
        fun typeOf(decorate: Int): Int {
            val variable = words[decorate + 1]
            val type = pointerTypes[variables[variable]]
            return descriptorTypes[type] ?: error("着色器 $id 包含不支持的描述符")
        }
        require(bindings.isNotEmpty())
        bindings.sortedWith(compareBy(::typeOf, { words[it + 3] }))
            .forEachIndexed { index, site -> words.put(site + 3, index) }
    }
}
