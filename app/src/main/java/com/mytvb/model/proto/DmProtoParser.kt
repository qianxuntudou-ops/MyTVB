package com.mytvb.model.proto

import com.google.protobuf.CodedInputStream

object DmProtoParser {

    data class SegmentMeta(
        val state: Int = 0,
        val aiFlag: DanmakuAIFlagProto = DanmakuAIFlagProto(),
        val colorfulSrc: List<DmColorfulProto> = emptyList()
    )

    data class SegmentElemScanResult(
        val meta: SegmentMeta,
        val elemCount: Int,
        /** 解析失败被丢弃的条目数(不在解析范围内的条目不计)。 */
        val droppedCount: Int = 0
    )

    fun parseSegment(bytes: ByteArray): DmSegMobileReplyProto {
        val input = CodedInputStream.newInstance(bytes)
        val elems = mutableListOf<DanmakuElemProto>()
        var state = 0
        var aiFlag = DanmakuAIFlagProto()
        val colorfulSrc = mutableListOf<DmColorfulProto>()
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(1, null) { parseElem(it) }?.let { elems += it }
                        }
                        2 -> input.readTypedField(tag, 0) { state = input.readInt32() }
                        3 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(3, null) { parseAiFlag(it) }?.let { aiFlag = it }
                        }
                        5 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(5, null) { parseColorful(it) }?.let { colorfulSrc += it }
                        }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DmSegMobileReplyProto(
            elems = elems,
            state = state,
            aiFlag = aiFlag,
            colorfulSrc = colorfulSrc
        )
    }

    fun parseSegmentMeta(bytes: ByteArray): SegmentMeta {
        val input = CodedInputStream.newInstance(bytes)
        var state = 0
        var aiFlag = DanmakuAIFlagProto()
        val colorfulSrc = mutableListOf<DmColorfulProto>()
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        2 -> state = input.readInt32()
                        3 -> aiFlag = parseAiFlag(input.readByteArray())
                        5 -> colorfulSrc += parseColorful(input.readByteArray())
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return SegmentMeta(
            state = state,
            aiFlag = aiFlag,
            colorfulSrc = colorfulSrc
        )
    }

    fun forEachSegmentElem(bytes: ByteArray, onElem: (DanmakuElemProto) -> Unit): Int =
        forEachSegmentElemWithMetaInProgressRange(bytes, null, null, onElem).elemCount

    fun forEachSegmentElemInProgressRange(
        bytes: ByteArray,
        startMs: Long?,
        endMs: Long?,
        onElem: (DanmakuElemProto) -> Unit
    ): Int = forEachSegmentElemWithMetaInProgressRange(bytes, startMs, endMs, onElem).elemCount

    fun forEachSegmentElemWithMetaInProgressRange(
        bytes: ByteArray,
        startMs: Long?,
        endMs: Long?,
        onElem: (DanmakuElemProto) -> Unit
    ): SegmentElemScanResult {
        val input = CodedInputStream.newInstance(bytes)
        var count = 0
        var dropped = 0
        var state = 0
        var aiFlag = DanmakuAIFlagProto()
        val colorfulSrc = mutableListOf<DmColorfulProto>()
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> {
                            val length = input.readRawVarint32()
                            val offset = input.totalBytesRead
                            if (startMs == null && endMs == null) {
                                // 单条解析失败只丢这一条;length 本身越界属于数据截断,
                                // 由 skipRawBytes 抛出让上层按失败处理,不能当作「没有弹幕」。
                                val elem = try {
                                    parseElem(length, input)
                                } catch (e: Exception) {
                                    skipRemainingMessageBytes(input, offset, length)
                                    dropped++
                                    null
                                }
                                elem?.let(onElem)
                            } else {
                                val oldLimit = input.pushLimit(length)
                                val progress = try {
                                    parseElemProgress(input)
                                } catch (e: Exception) {
                                    -1
                                }
                                skipRemainingMessageBytes(input, offset, length)
                                input.popLimit(oldLimit)
                                if ((startMs == null || progress >= startMs) &&
                                    (endMs == null || progress < endMs)
                                ) {
                                    val elem = try {
                                        parseElem(bytes, offset, length)
                                    } catch (e: Exception) {
                                        dropped++
                                        null
                                    }
                                    elem?.let(onElem)
                                }
                            }
                            count++
                        }
                        2 -> input.readTypedField(tag, 0) { state = input.readInt32() }
                        3 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(3, null) { parseAiFlag(it) }?.let { aiFlag = it }
                        }
                        5 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(5, null) { parseColorful(it) }?.let { colorfulSrc += it }
                        }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return SegmentElemScanResult(
            meta = SegmentMeta(
                state = state,
                aiFlag = aiFlag,
                colorfulSrc = colorfulSrc
            ),
            elemCount = count,
            droppedCount = dropped
        )
    }

    fun parseView(bytes: ByteArray, onError: ((String) -> Unit)? = null): DmWebViewReplyProto {
        val input = CodedInputStream.newInstance(bytes)
        var segmentDurationMs = 0
        var totalSegments = 0
        var totalCount = 0L
        val specialDanmakuUrls = mutableListOf<String>()
        var smartFilterConfig = DmSmartFilterConfigProto()
        var playerConfig = DanmuWebPlayerConfigProto()
        val reportFilters = mutableListOf<String>()
        val commandDms = mutableListOf<CommandDmProto>()
        val restrictPeriods = mutableListOf<DmRestrictPeriodProto>()

        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        4 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(4, onError) { parseDmSge(it) }?.let { dmSge ->
                                segmentDurationMs = dmSge.first
                                totalSegments = dmSge.second
                            }
                        }
                        5 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(5, onError) { parseDanmakuFlagConfig(it) }?.let {
                                smartFilterConfig = it
                            }
                        }
                        6 -> input.readLengthDelimited(tag) { specialDanmakuUrls += it.decodeLenient() }
                        8 -> input.readTypedField(tag, 0) { totalCount = input.readInt64() }
                        9 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(9, onError) { parseCommandDm(it) }?.let { commandDms += it }
                        }
                        10 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(10, onError) { parseDanmuWebPlayerConfig(it) }?.let { parsed ->
                                playerConfig = parsed
                                smartFilterConfig = smartFilterConfig.copy(
                                    playerLevel = parsed.aiLevel,
                                    playerEnabled = parsed.aiSwitch
                                )
                            }
                        }
                        11 -> input.readLengthDelimited(tag) { reportFilters += it.decodeLenient() }
                        19 -> input.readLengthDelimited(tag) {
                            parseOrDiscard(19, onError) { parseDmRestrictPeriod(it) }?.let {
                                restrictPeriods += it
                            }
                        }
                        else -> input.skipField(tag)
                    }
                }
            }
        }

        return DmWebViewReplyProto(
            segmentDurationMs = segmentDurationMs,
            totalSegments = totalSegments,
            totalCount = totalCount,
            specialDanmakuUrls = specialDanmakuUrls,
            smartFilterConfig = smartFilterConfig,
            playerConfig = playerConfig,
            reportFilters = reportFilters,
            commandDms = commandDms,
            restrictPeriods = restrictPeriods
        )
    }

    private fun parseDanmakuFlagConfig(bytes: ByteArray): DmSmartFilterConfigProto {
        val input = CodedInputStream.newInstance(bytes)
        var cloudLevel = 0
        var cloudText = ""
        var cloudSwitch = 0
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readTypedField(tag, 0) { cloudLevel = input.readInt32() }
                        2 -> input.readLengthDelimited(tag) { cloudText = it.decodeLenient() }
                        3 -> input.readTypedField(tag, 0) { cloudSwitch = input.readInt32() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DmSmartFilterConfigProto(
            cloudLevel = cloudLevel,
            cloudText = cloudText,
            cloudSwitch = cloudSwitch
        )
    }

    private fun parseDanmuWebPlayerConfig(bytes: ByteArray): DanmuWebPlayerConfigProto {
        val input = CodedInputStream.newInstance(bytes)
        var dmSwitch = true
        var aiSwitch = false
        var aiLevel = 0
        var typeTop = true
        var typeScroll = true
        var typeBottom = true
        var typeColor = true
        var typeSpecial = true
        var preventShade = false
        var dmask = false
        var opacity = 1f
        var speedPlus = 1f
        var fontSize = 1f
        var fontFamily = ""
        var bold = false
        var fontBorder = 0
        var seniorModeSwitch = true
        var typeTopBottom = true
        var dmArea = 0
        var dmDensity = 0
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readTypedField(tag, 0) { dmSwitch = input.readBool() }
                        2 -> input.readTypedField(tag, 0) { aiSwitch = input.readBool() }
                        3 -> input.readTypedField(tag, 0) { aiLevel = input.readInt32() }
                        4 -> input.readTypedField(tag, 0) { typeTop = input.readBool() }
                        5 -> input.readTypedField(tag, 0) { typeScroll = input.readBool() }
                        6 -> input.readTypedField(tag, 0) { typeBottom = input.readBool() }
                        7 -> input.readTypedField(tag, 0) { typeColor = input.readBool() }
                        8 -> input.readTypedField(tag, 0) { typeSpecial = input.readBool() }
                        9 -> input.readTypedField(tag, 0) { preventShade = input.readBool() }
                        10 -> input.readTypedField(tag, 0) { dmask = input.readBool() }
                        11 -> input.readTypedField(tag, 5) { opacity = input.readFloat() }
                        13 -> input.readTypedField(tag, 5) { speedPlus = input.readFloat() }
                        14 -> input.readTypedField(tag, 5) { fontSize = input.readFloat() }
                        17 -> input.readLengthDelimited(tag) { fontFamily = it.decodeLenient() }
                        18 -> input.readTypedField(tag, 0) { bold = input.readBool() }
                        19 -> input.readTypedField(tag, 0) { fontBorder = input.readInt32() }
                        21 -> input.readTypedField(tag, 0) { seniorModeSwitch = input.readBool() }
                        24 -> input.readTypedField(tag, 0) { typeTopBottom = input.readBool() }
                        25 -> input.readTypedField(tag, 0) { dmArea = input.readInt32() }
                        26 -> input.readTypedField(tag, 0) { dmDensity = input.readInt32() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DanmuWebPlayerConfigProto(
            dmSwitch = dmSwitch,
            aiSwitch = aiSwitch,
            aiLevel = aiLevel,
            typeTop = typeTop,
            typeScroll = typeScroll,
            typeBottom = typeBottom,
            typeColor = typeColor,
            typeSpecial = typeSpecial,
            preventShade = preventShade,
            dmask = dmask,
            opacity = opacity,
            speedPlus = speedPlus,
            fontSize = fontSize,
            fontFamily = fontFamily,
            bold = bold,
            fontBorder = fontBorder,
            seniorModeSwitch = seniorModeSwitch,
            typeTopBottom = typeTopBottom,
            dmArea = dmArea,
            dmDensity = dmDensity
        )
    }

    private fun parseCommandDm(bytes: ByteArray): CommandDmProto {
        val input = CodedInputStream.newInstance(bytes)
        var command = ""
        var text = ""
        var stimeMs = 0L
        var dmid = 0L
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        4 -> input.readLengthDelimited(tag) { command = it.decodeLenient() }
                        5 -> input.readLengthDelimited(tag) { text = it.decodeLenient() }
                        6 -> stimeMs = input.readTimeMsByWireType(tag)
                        10 -> dmid = input.readDmidByWireType(tag)
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return CommandDmProto(
            command = command,
            text = text,
            stimeMs = stimeMs,
            dmid = dmid
        )
    }

    private fun parseDmRestrictPeriod(bytes: ByteArray): DmRestrictPeriodProto {
        val input = CodedInputStream.newInstance(bytes)
        var startMs = 0L
        var endMs = 0L
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readTypedField(tag, 0) { startMs = input.readInt64() }
                        2 -> input.readTypedField(tag, 0) { endMs = input.readInt64() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DmRestrictPeriodProto(
            startMs = startMs,
            endMs = endMs
        )
    }

    /**
     * 按线型读取:线型与预期相符才读,不符则把整个字段跳过。
     * 只按字段号分支而不看线型时,线上一旦改了类型(如数值变字符串)会把长度前缀当数值读走,
     * 之后整条消息全部错位——CommandDm 字段 10 就这样让带互动弹幕的视频丢了整份元数据。
     */
    private inline fun CodedInputStream.readTypedField(tag: Int, wireType: Int, read: () -> Unit) {
        if ((tag and 0x7) == wireType) read() else skipField(tag)
    }

    private inline fun CodedInputStream.readLengthDelimited(tag: Int, read: (ByteArray) -> Unit) {
        if ((tag and 0x7) == 2) read(readByteArray()) else skipField(tag)
    }

    /** 宽松解码:非法 UTF-8 用替换符,不抛异常(弹幕正文来自用户,不能因个别坏字节丢掉整条)。 */
    private fun ByteArray.decodeLenient(): String = String(this, Charsets.UTF_8)

    /** 子消息解析失败只丢弃该子消息并上报,不让外层整份作废。 */
    private inline fun <T> parseOrDiscard(fieldNumber: Int, noinline onError: ((String) -> Unit)?, parse: () -> T): T? {
        return try {
            parse()
        } catch (e: Exception) {
            onError?.invoke("字段 $fieldNumber 解析失败已丢弃: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun CodedInputStream.readTimeMsByWireType(tag: Int): Long {
        return when (tag and 0x7) {
            0 -> readInt64()
            1 -> (readDouble() * 1000L).toLong()
            5 -> (readFloat() * 1000L).toLong()
            else -> {
                skipField(tag)
                0L
            }
        }
    }

    /**
     * CommandDm 字段 10 是 idStr（弹幕 dmid 的十进制字符串，length-delimited）；旧形态为 int64。
     * 必须按线型分派：此前无条件 readInt64() 会把字符串长度当数值读走，后续全部错位并抛
     * InvalidProtocolBufferException，任何带互动弹幕的视频整份 view 元数据都会解析失败。
     */
    private fun CodedInputStream.readDmidByWireType(tag: Int): Long {
        return when (tag and 0x7) {
            0 -> readInt64()
            2 -> readString().trim().toLongOrNull() ?: 0L
            else -> {
                skipField(tag)
                0L
            }
        }
    }

    private fun parseElem(bytes: ByteArray): DanmakuElemProto {
        return parseElem(CodedInputStream.newInstance(bytes))
    }

    private fun parseElem(length: Int, input: CodedInputStream): DanmakuElemProto {
        val oldLimit = input.pushLimit(length)
        return try {
            parseElem(input)
        } finally {
            input.popLimit(oldLimit)
        }
    }

    private fun parseElem(bytes: ByteArray, offset: Int, length: Int): DanmakuElemProto {
        return parseElem(CodedInputStream.newInstance(bytes, offset, length))
    }

    private fun parseElem(input: CodedInputStream): DanmakuElemProto {
        var id = 0L
        var progress = 0
        var mode = 1
        var fontSize = 25
        var color = 0xFFFFFFFF.toInt()
        var colorful = 0
        var midHash = ""
        var content = ""
        var ctime = 0L
        var weight = 0
        var pool = 0
        var action = ""
        var attr = 0
        var idStr = ""
        var animation = ""

        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readTypedField(tag, 0) { id = input.readInt64() }
                        2 -> input.readTypedField(tag, 0) { progress = input.readInt32() }
                        3 -> input.readTypedField(tag, 0) { mode = input.readInt32() }
                        4 -> input.readTypedField(tag, 0) { fontSize = input.readInt32() }
                        5 -> input.readTypedField(tag, 0) { color = input.readUInt32().toInt() }
                        24 -> input.readTypedField(tag, 0) { colorful = input.readInt32() }
                        6 -> input.readLengthDelimited(tag) { midHash = it.decodeLenient() }
                        7 -> input.readLengthDelimited(tag) { content = it.decodeLenient() }
                        8 -> input.readTypedField(tag, 0) { ctime = input.readInt64() }
                        9 -> input.readTypedField(tag, 0) { weight = input.readInt32() }
                        10 -> input.readLengthDelimited(tag) { action = it.decodeLenient() }
                        11 -> input.readTypedField(tag, 0) { pool = input.readInt32() }
                        13 -> input.readTypedField(tag, 0) { attr = input.readInt32() }
                        12 -> input.readLengthDelimited(tag) { idStr = it.decodeLenient() }
                        14 -> input.readLengthDelimited(tag) { animation = it.decodeLenient() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }

        return DanmakuElemProto(
            id = id,
            progress = progress,
            mode = mode,
            fontSize = fontSize,
            color = color,
            colorful = colorful,
            midHash = midHash,
            content = content,
            ctime = ctime,
            weight = weight,
            pool = pool,
            action = action,
            attr = attr,
            idStr = idStr,
            animation = animation
        )
    }

    private fun parseElemProgress(bytes: ByteArray): Int {
        return parseElemProgress(CodedInputStream.newInstance(bytes))
    }

    private fun parseElemProgress(input: CodedInputStream): Int {
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        2 -> input.readTypedField(tag, 0) { return input.readInt32() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return 0
    }

    private fun skipRemainingMessageBytes(input: CodedInputStream, offset: Int, length: Int) {
        val remainingBytes = offset + length - input.totalBytesRead
        if (remainingBytes > 0) {
            input.skipRawBytes(remainingBytes)
        }
    }

    private fun parseDmSge(bytes: ByteArray): Pair<Int, Int> {
        val input = CodedInputStream.newInstance(bytes)
        var pageSize = 0
        var totalSegments = 0
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> input.readTypedField(tag, 0) { pageSize = input.readInt32() }
                        2 -> input.readTypedField(tag, 0) { totalSegments = input.readInt32() }
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return pageSize to totalSegments
    }

    private fun parseAiFlag(bytes: ByteArray): DanmakuAIFlagProto {
        val input = CodedInputStream.newInstance(bytes)
        val dmFlags = mutableListOf<DanmakuFlagProto>()
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> dmFlags += parseAiFlagItem(input.readByteArray())
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DanmakuAIFlagProto(dmFlags = dmFlags)
    }

    private fun parseAiFlagItem(bytes: ByteArray): DanmakuFlagProto {
        val input = CodedInputStream.newInstance(bytes)
        var dmid = 0L
        var flag = 0
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> dmid = input.readInt64()
                        2 -> flag = input.readUInt32().toInt()
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DanmakuFlagProto(dmid = dmid, flag = flag)
    }

    private fun parseColorful(bytes: ByteArray): DmColorfulProto {
        val input = CodedInputStream.newInstance(bytes)
        var type = 0
        var src = ""
        while (!input.isAtEnd) {
            when (val tag = input.readTag()) {
                0 -> break
                else -> {
                    when (tag ushr 3) {
                        1 -> type = input.readInt32()
                        2 -> src = input.readString()
                        else -> input.skipField(tag)
                    }
                }
            }
        }
        return DmColorfulProto(type = type, src = src)
    }
}
