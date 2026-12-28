package com.music.bitchord.playback.smart

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * SCNet in 11 stages run one after the other (tools/models/staged_scnet.py writes the file). One stage's weights and
 * the results still needed are all it holds: 136 MB for one chunk on the M6 against 293 to 298 MB for the whole model,
 * same output bit for bit. Results that would only wait for the last stages are made again instead of kept, which costs
 * about a tenth more time and needs nothing on disk.
 */
internal class StagedStemModel(private val file: File) {
    class Tensor(val name: String, val shape: LongArray) {
        val floats: Int = shape.fold(1L) { a, b -> a * b }.toInt()
    }

    class Stage(val offset: Long, val length: Int, val slices: Int, val spare: Int,
                val inputs: List<Tensor>, val outputs: List<Tensor>)

    val stages: List<Stage>
    private val base: Long

    init {
        DataInputStream(file.inputStream().buffered()).use { source ->
            val magic = ByteArray(MAGIC.size).also(source::readFully)
            require(magic.contentEquals(MAGIC)) { "not a staged model" }
            val text = ByteArray(source.readInt()).also(source::readFully)
            base = MAGIC.size + 4L + text.size
            stages = parse(text.decodeToString())
        }
    }

    /**
     * One chunk. [prepare] writes the network's input and may be asked twice; [consume] gets the output as frames
     * [from, to), in order. False when [stop] ended it or a callback refused; whatever [consume] already got is then
     * only part of a chunk and must be thrown away with its job. Throws what ONNX Runtime throws.
     */
    fun run(
        threads: Int,
        dsp: StemDsp,
        stop: () -> Boolean,
        prepare: (ByteBuffer) -> Boolean,
        consume: (from: Int, to: Int, output: ByteBuffer) -> Boolean,
    ): Boolean {
        val environment = OrtEnvironment.getEnvironment()
        val held = HashMap<String, ByteBuffer>()
        fun allocate(floats: Int): ByteBuffer =
            checkNotNull(dsp.allocate(floats)) { "no memory for a stage" }.order(ByteOrder.nativeOrder())
        try {
            for ((step, number) in ORDER.withIndex()) {
                val stage = stages[number]
                AudioCriticalWindow.awaitIfCritical(stop)
                if (stop()) return false
                for (input in stage.inputs) if (input.name !in held) {
                    check(input.name == INPUT) { "stage $number misses ${input.name}" }
                    val buffer = allocate(input.floats).also { held[INPUT] = it }
                    if (!prepare(buffer)) return false
                }
                val last = stage.outputs.any { it.name == OUTPUT }
                if (!last) for (output in stage.outputs) {
                    held.remove(output.name)?.let(dsp::free)
                    held[output.name] = allocate(output.floats)
                }
                val session = NpuSession.openCpuStage(read(stage), threads)
                try {
                    val frames = stage.inputs.first().shape.last().toInt()
                    for (slice in 0 until stage.slices) {
                        val from = frames * slice / stage.slices
                        val to = frames * (slice + 1) / stage.slices
                        if (!runSlice(environment, session, stage, held, from, to, last, ::allocate, dsp, stop, consume)) return false
                    }
                } finally {
                    NpuSession.close(session)
                }
                for (name in held.keys.filterNot { neededAfter(step, it) }) held.remove(name)?.let(dsp::free)
            }
            return true
        } finally {
            held.values.forEach(dsp::free)
        }
    }

    private fun runSlice(
        environment: OrtEnvironment, session: OrtSession, stage: Stage, held: Map<String, ByteBuffer>,
        from: Int, to: Int, last: Boolean, allocate: (Int) -> ByteBuffer, dsp: StemDsp, stop: () -> Boolean,
        consume: (Int, Int, ByteBuffer) -> Boolean,
    ): Boolean {
        val whole = stage.slices == 1
        val frames = stage.inputs.first().shape.last().toInt()
        val low = if (whole) 0 else maxOf(0, from - stage.spare)
        val high = if (whole) frames else minOf(frames, to + stage.spare)
        val width = high - low
        val own = ArrayList<ByteBuffer>()
        val tensors = ArrayList<OnnxTensor>()
        fun temporary(floats: Int) = allocate(floats).also(own::add)
        try {
            val inputs = HashMap<String, OnnxTensor>()
            for (input in stage.inputs) {
                val source = held.getValue(input.name)
                val rows = input.floats / input.shape.last().toInt()
                val buffer = if (whole) source else temporary(rows * width).also {
                    copyRows(source.asFloatBuffer(), frames, low, it.asFloatBuffer(), width, 0, width, rows)
                }
                inputs[input.name] = tensor(environment, buffer, input, if (whole) null else width).also(tensors::add)
            }
            if (ZERO in session.inputNames) {
                inputs[ZERO] = OnnxTensor.createTensor(environment, LongBuffer.wrap(longArrayOf(0L)), longArrayOf(1L)).also(tensors::add)
            }
            val made = stage.outputs.map { output ->
                val rows = output.floats / output.shape.last().toInt()
                if (whole) held.getValue(output.name) else temporary(rows * width)
            }
            val outputs = stage.outputs.withIndex().associate { (i, output) ->
                output.name to tensor(environment, made[i], output, if (whole) null else width).also(tensors::add)
            }
            var terminated = false
            OrtSession.RunOptions().use { options ->
                try {
                    OrtStemEngine.preemptibleRun(stop, terminate = { terminated = true; options.setTerminate(true) }) {
                        session.run(inputs, emptySet(), outputs, options).close()
                    }
                } catch (failure: Throwable) {
                    if (terminated || stop()) return false
                    throw failure
                }
            }
            if (stop()) return false
            if (whole) return true
            if (last) {
                // Only the frames that are this slice's own, packed as the DSP reads them.
                val output = stage.outputs.single()
                val rows = output.floats / output.shape.last().toInt()
                val packed = temporary(rows * (to - from))
                copyRows(made.single().asFloatBuffer(), width, from - low, packed.asFloatBuffer(), to - from, 0, to - from, rows)
                return consume(from, to, packed)
            }
            for ((i, output) in stage.outputs.withIndex()) {
                val rows = output.floats / output.shape.last().toInt()
                copyRows(made[i].asFloatBuffer(), width, from - low, held.getValue(output.name).asFloatBuffer(), frames, from, to - from, rows)
            }
            return true
        } finally {
            tensors.forEach { runCatching { it.close() } }
            own.forEach(dsp::free)
        }
    }

    private fun tensor(environment: OrtEnvironment, buffer: ByteBuffer, of: Tensor, width: Int?): OnnxTensor {
        val shape = of.shape.copyOf()
        if (width != null) shape[shape.size - 1] = width.toLong()
        return OnnxTensor.createTensor(environment, buffer.asFloatBuffer(), shape)
    }

    private fun read(stage: Stage): ByteArray = RandomAccessFile(file, "r").use {
        it.seek(base + stage.offset)
        ByteArray(stage.length).also(it::readFully)
    }

    /** Whether a later step reads [name] before some step makes it again. */
    private fun neededAfter(step: Int, name: String): Boolean {
        if (name == INPUT) return false
        for (later in step + 1 until ORDER.size) {
            val stage = stages[ORDER[later]]
            if (stage.inputs.any { it.name == name }) return true
            if (stage.outputs.any { it.name == name }) return false
        }
        return false
    }

    internal companion object {
        private val MAGIC = "BTSTAGE1".toByteArray()
        private const val INPUT = "mix_spec"
        private const val OUTPUT = "stems_spec"
        private const val ZERO = "lm_zero"
        /** The encoder (0, 1, 2) runs again for the decoder, and stage 0 once more for the last stage. */
        val ORDER = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 0, 1, 2, 9, 0, 10)

        fun parse(text: String): List<Stage> {
            val lines = text.lines().filter { it.isNotBlank() }.iterator()
            val stages = ArrayList<Stage>()
            while (lines.hasNext()) {
                val n = lines.next().split(' ')
                fun tensors(count: Int) = List(count) {
                    val part = lines.next().split(' ')
                    Tensor(part[0], LongArray(part.size - 1) { i -> part[i + 1].toLong() })
                }
                stages += Stage(n[0].toLong(), n[1].toInt(), n[2].toInt(), n[3].toInt(), tensors(n[4].toInt()), tensors(n[5].toInt()))
            }
            require(stages.size == ORDER.max() + 1) { "unexpected number of stages" }
            return stages
        }

        /** [rows] rows of [width] floats between two planes whose rows are [sourceWidth] and [targetWidth] long. */
        fun copyRows(source: FloatBuffer, sourceWidth: Int, sourceAt: Int, target: FloatBuffer, targetWidth: Int, targetAt: Int,
                     width: Int, rows: Int) {
            val row = FloatArray(width)
            for (r in 0 until rows) {
                // Through Buffer: Android has no FloatBuffer.position returning FloatBuffer before API 34.
                (source as Buffer).position(r * sourceWidth + sourceAt)
                source.get(row)
                (target as Buffer).position(r * targetWidth + targetAt)
                target.put(row)
            }
        }
    }
}
