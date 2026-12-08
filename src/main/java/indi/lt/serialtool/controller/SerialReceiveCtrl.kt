package indi.lt.serialtool.controller

import com.fazecast.jSerialComm.SerialPort
import indi.lt.serialtool.component.InlineCssRegexHighlighter
import indi.lt.serialtool.component.MyStyleClassedTextArea
import indi.lt.serialtool.component.SerialPortCombBox
import indi.lt.serialtool.component.SerialToggleButton
import indi.lt.serialtool.component.StatusIndicator
import indi.lt.serialtool.data.BoundedDisplayBuffer
import indi.lt.serialtool.data.BufferedDisplayLine
import indi.lt.serialtool.data.SerialPortSettings
import indi.lt.serialtool.data.ZipDataProvider
import indi.lt.serialtool.global.ConfigManager
import indi.lt.serialtool.global.FontSettingsManager
import indi.lt.serialtool.service.AutoSaveService
import indi.lt.serialtool.service.SerialReadService
import indi.lt.serialtool.utils.UIUtil
import javafx.application.Platform
import javafx.beans.value.ObservableValue
import javafx.collections.FXCollections
import javafx.fxml.FXML
import javafx.fxml.FXMLLoader
import javafx.fxml.Initializable
import javafx.scene.control.*
import javafx.scene.input.MouseButton
import javafx.scene.input.MouseEvent
import javafx.scene.layout.BorderPane
import javafx.scene.layout.HBox
import javafx.stage.FileChooser
import javafx.util.Callback
import javafx.util.StringConverter
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import java.io.FileWriter
import java.io.IOException
import java.net.URL
import java.util.ResourceBundle
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 接收模式逻辑
 */
class SerialReceiveCtrl : Initializable, ZipDataProvider {
    private val logger: Logger = LogManager.getLogger(MainController::class.java)

    @FXML
    private lateinit var rootPane: BorderPane

    @FXML
    private lateinit var menuBar: MenuBar

    @FXML
    private lateinit var lbSerialName: Label

    @FXML
    private lateinit var cbSerialList: SerialPortCombBox

    @FXML
    private lateinit var cbBautRateList: ComboBox<Int>

    @FXML
    private lateinit var textAreaOrigin: MyStyleClassedTextArea

    @FXML
    private lateinit var textAreaFilter: MyStyleClassedTextArea

    @FXML
    private lateinit var btnOpenSerial: SerialToggleButton

    @FXML
    private lateinit var cbTimeDisplay: CheckBox

    @FXML
    private lateinit var cbHexDisplay: CheckBox

    @FXML
    private lateinit var cbHighlightKeyword: CheckBox

    @FXML
    private lateinit var tfKeyWord: TextField

    @FXML
    private lateinit var lbRecvBytes: Label

    @FXML
    private lateinit var btnMoreSettings: Button

    @FXML
    private var statusIndicator: StatusIndicator? = null

    private var serialReadService: SerialReadService? = null
    private var highlighter: InlineCssRegexHighlighter? = null
    private var filterHighlighter: InlineCssRegexHighlighter? = null
    private var keyLastSerial: String? = null
    private var serialPortSettings: SerialPortSettings = SerialPortSettings.createDefault()
    private var autoSaveService: AutoSaveService? = null
    private var recvBytesBase: Long = 0L

    private val pendingDisplayLines = ConcurrentLinkedQueue<BufferedDisplayLine>()
    private val uiFlushQueued = AtomicBoolean(false)
    private val filterRebuildRunning = AtomicBoolean(false)
    private val filterRebuildDirty = AtomicBoolean(false)
    private val filterRebuildVersion = AtomicLong(0L)

    private val filterRebuildExecutor = Executors.newSingleThreadExecutor(ThreadFactory { runnable ->
        Thread(runnable, "serial-receive-filter").apply { isDaemon = true }
    })

    private val originBuffer = BoundedDisplayBuffer(1024L)
    private val filterBuffer = BoundedDisplayBuffer(1024L)
    private var nextSourceOrdinal = 0L
    private var highlightedSourceOrdinal: Long? = null
    private val filterVisibleOrdinals = ArrayList<Long>()
    private var filterVisibleStart = 0

    override fun initialize(url: URL?, resourceBundle: ResourceBundle?) {
        highlighter = InlineCssRegexHighlighter(textAreaOrigin)
        filterHighlighter = InlineCssRegexHighlighter(textAreaFilter)
        textAreaOrigin.maxLines = 0
        textAreaFilter.maxLines = 0
        initBautRateList()
        registerSerialEvent()
        bindFormStatePersistence()
        initDisplayBuffers()
        initFilterNavigation()
        initAutoSaveService()
        initStatusIndicator()
    }

    private fun persistenceScope(): String {
        val scope = keyLastSerial?.takeIf { it.isNotBlank() } ?: "default"
        return "receiveMode.$scope"
    }

    private fun formKey(name: String): String {
        return "${persistenceScope()}.form.$name"
    }

    private fun serialSettingsKey(): String {
        return "${persistenceScope()}.serialSettings"
    }

    private fun applyPersistedState() {
        serialPortSettings = ConfigManager.getObject(
            serialSettingsKey(),
            SerialPortSettings::class.java,
            SerialPortSettings.createDefault()
        )
        cbSerialList.setSerialPortSettings(serialPortSettings)
        cbBautRateList.selectionModel.select(serialPortSettings.baudRate)
        cbBautRateList.value = serialPortSettings.baudRate
        restoreFormState()
    }

    private fun registerSerialEvent() {
        initOpenSerialButtonAction()
        initBautRateComboBoxAction()
        initMoreSettingsButtonAction()
    }

    private fun restoreFormState() {
        cbHexDisplay.isSelected = ConfigManager.get(formKey("hexDisplay"), Boolean::class.java, false)
        cbTimeDisplay.isSelected = ConfigManager.get(formKey("timeDisplay"), Boolean::class.java, false)
        cbHighlightKeyword.isSelected = ConfigManager.get(formKey("highlightKeyword"), Boolean::class.java, false)
        tfKeyWord.text = ConfigManager.get(formKey("keyword"), "")
        highlighter?.setPatternText(tfKeyWord.text ?: "")
        filterHighlighter?.setPatternText(tfKeyWord.text ?: "")
        requestFilterRebuild()
    }

    private fun bindFormStatePersistence() {
        cbHexDisplay.selectedProperty().addListener { _, _, newVal ->
            ConfigManager.put(formKey("hexDisplay"), newVal.toString())
            refreshRenderedAreas()
        }
        cbTimeDisplay.selectedProperty().addListener { _, _, newVal ->
            ConfigManager.put(formKey("timeDisplay"), newVal.toString())
            refreshRenderedAreas()
        }
        cbHighlightKeyword.selectedProperty().addListener { _, _, newVal ->
            ConfigManager.put(formKey("highlightKeyword"), newVal.toString())
            filterHighlighter?.invalidateFullHighlight()
            requestFilterRebuild()
        }
        tfKeyWord.textProperty().addListener { _, _, newVal ->
            ConfigManager.put(formKey("keyword"), newVal ?: "")
            highlighter?.setPatternText(newVal ?: "")
            filterHighlighter?.setPatternText(newVal ?: "")
            filterHighlighter?.invalidateFullHighlight()
            requestFilterRebuild()
        }
    }

    private fun initMoreSettingsButtonAction() {
        btnMoreSettings.setOnAction { showMoreSettings() }
    }

    fun showMoreSettings() {
        try {
            val loader = FXMLLoader(javaClass.getResource("/fxml/serial-settings-dialog.fxml"))
            val dialogPane = loader.load<DialogPane>()
            val dialogCtrl = loader.getController<SerialSettingsDialogCtrl>()
            dialogCtrl.setSettings(serialPortSettings)

            val dialog = Dialog<SerialPortSettings>()
            dialog.dialogPane = dialogPane
            dialog.title = "串口参数设置"
            dialog.headerText = "自定义串口参数"
            FontSettingsManager.configureDialog(dialog)
            dialog.resultConverter = Callback<ButtonType, SerialPortSettings> { buttonType ->
                if (buttonType == ButtonType.OK) {
                    dialogCtrl.updateSettingsFromUI()
                    dialogCtrl.getSettings()
                } else {
                    null
                }
            }

            dialog.showAndWait().ifPresent { settings ->
                serialPortSettings = settings
                ConfigManager.putObject(serialSettingsKey(), settings)
                cbSerialList.setSerialPortSettings(settings)
                cbBautRateList.value = settings.baudRate
                UIUtil.showToast("串口参数已更新")
            }
        } catch (e: Exception) {
            logger.error("显示串口设置对话框失败", e)
            UIUtil.showToast("打开设置对话框失败")
        }
    }

    @FXML
    private fun restoreScrolling() {
        highlightedSourceOrdinal = null
        textAreaOrigin.clearJumpHighlight()
        val caret = textAreaOrigin.area.caretPosition
        textAreaOrigin.area.selectRange(caret, caret)
        textAreaOrigin.restoreAutoScrollToEnd()
        textAreaFilter.restoreAutoScrollToEnd()
    }

    private fun initFilterNavigation() {
        textAreaFilter.area.addEventHandler(MouseEvent.MOUSE_CLICKED) { event ->
            if (event.button != MouseButton.PRIMARY || event.clickCount != 2) {
                return@addEventHandler
            }
            val point = textAreaFilter.area.sceneToLocal(event.sceneX, event.sceneY)
            val filterRow = textAreaFilter.getParagraphIndexAt(point.x, point.y)
            val visibleIndex = filterVisibleStart + filterRow
            if (filterRow < 0 || visibleIndex >= filterVisibleOrdinals.size) {
                return@addEventHandler
            }
            val sourceOrdinal = filterVisibleOrdinals[visibleIndex]
            val firstSource = originBuffer.firstLine()
            val sourceRow = if (firstSource == null) -1L else sourceOrdinal - firstSource.sourceOrdinal
            if (sourceRow < 0 || sourceRow >= originBuffer.size()) {
                UIUtil.showToast("对应的源日志已从显示缓冲区移除")
                return@addEventHandler
            }
            textAreaOrigin.setAutoScroll(false)
            textAreaFilter.setAutoScroll(false)
            highlightedSourceOrdinal = sourceOrdinal
            textAreaOrigin.selectAndShowParagraph(sourceRow.toInt())
        }
    }

    private fun restoreSourceHighlight() {
        val sourceOrdinal = highlightedSourceOrdinal ?: return
        val firstSource = originBuffer.firstLine()
        val sourceRow = if (firstSource == null) -1L else sourceOrdinal - firstSource.sourceOrdinal
        if (sourceRow < 0 || sourceRow >= originBuffer.size()) {
            highlightedSourceOrdinal = null
            textAreaOrigin.clearJumpHighlight()
            return
        }
        textAreaOrigin.highlightParagraph(sourceRow.toInt())
    }

    private fun setFilterVisibleLines(lines: List<BufferedDisplayLine>) {
        filterVisibleOrdinals.clear()
        filterVisibleStart = 0
        lines.forEach { filterVisibleOrdinals.add(it.sourceOrdinal) }
    }

    private fun appendFilterVisibleLines(lines: List<BufferedDisplayLine>, removedCount: Int) {
        filterVisibleStart = (filterVisibleStart + removedCount).coerceAtMost(filterVisibleOrdinals.size)
        lines.forEach { filterVisibleOrdinals.add(it.sourceOrdinal) }
        if (filterVisibleStart > 1024 && filterVisibleStart >= filterVisibleOrdinals.size / 2) {
            filterVisibleOrdinals.subList(0, filterVisibleStart).clear()
            filterVisibleStart = 0
        }
    }

    @FXML
    private fun clearLogs() {
        highlightedSourceOrdinal = null
        pendingDisplayLines.clear()
        filterRebuildVersion.incrementAndGet()
        filterRebuildDirty.set(false)
        originBuffer.clear()
        filterBuffer.clear()
        setFilterVisibleLines(emptyList())
        textAreaOrigin.setText("")
        textAreaFilter.setText("")
        highlighter?.resetTracking()
        filterHighlighter?.invalidateFullHighlight()
        filterHighlighter?.resetTracking()
        serialReadService?.resetRecvBytesCount()
        recvBytesBase = 0L
        lbRecvBytes.text = formatBytes(0L)
        statusIndicator?.setNormal()
    }

    @FXML
    private fun saveOriginLogs() {
        val content = textAreaOrigin.text
        if (content.isNullOrEmpty()) {
            logger.info("没有日志内容可保存")
            return
        }

        val fileChooser = FileChooser().apply {
            title = "保存日志文件"
            extensionFilters.addAll(
                FileChooser.ExtensionFilter("文本文件", "*.txt"),
                FileChooser.ExtensionFilter("所有文件", "*.*")
            )
        }

        val file = fileChooser.showSaveDialog(textAreaOrigin.scene.window) ?: return
        try {
            FileWriter(file, false).use { writer ->
                writer.write(content)
                logger.info("日志已保存到: ${file.absolutePath}")
            }
        } catch (e: IOException) {
            logger.error("保存日志失败", e)
        }
    }

    @FXML
    private fun saveFilterLogs() {
        val content = textAreaFilter.text
        if (content.isNullOrEmpty()) {
            logger.info("没有过滤日志可保存")
            return
        }

        val fileChooser = FileChooser().apply {
            title = "保存过滤日志文件"
            extensionFilters.addAll(
                FileChooser.ExtensionFilter("文本文件", "*.txt"),
                FileChooser.ExtensionFilter("所有文件", "*.*")
            )
        }

        val file = fileChooser.showSaveDialog(textAreaFilter.scene.window) ?: return
        try {
            FileWriter(file, false).use { writer ->
                writer.write(content)
                logger.info("过滤日志已保存到: ${file.absolutePath}")
            }
        } catch (e: IOException) {
            logger.error("保存过滤日志失败", e)
        }
    }

    fun initSerialComboBoxAction() {
        cbSerialList.init(
            keyLastSerial,
            { UIUtil.getSelectedInt(cbBautRateList, 115200) },
            btnOpenSerial.selectedProperty(),
            SerialPort.TIMEOUT_READ_SEMI_BLOCKING,
            getReceiveTimeoutMs()
        )
    }

    private fun initOpenSerialButtonAction() {
        cbSerialList.disableProperty().bind(btnOpenSerial.disableProperty())
        btnOpenSerial.selectedProperty().addListener { _: ObservableValue<out Boolean>?, _: Boolean?, newVal: Boolean ->
            if (newVal) {
                btnOpenSerial.isDisable = true
                cbSerialList.setTimeoutMillis(getReceiveTimeoutMs())
                cbSerialList.openSelectedSerial()
            } else {
                closeSelectSerial()
            }
        }

        cbSerialList.setOnOpenSucceed {
            btnOpenSerial.isDisable = false
            prepareReceiveSession()
        }

        cbSerialList.setOnOpenFailed {
            btnOpenSerial.isDisable = false
            btnOpenSerial.isSelected = false
        }
    }

    private fun prepareReceiveSession() {
        pendingDisplayLines.clear()
        filterRebuildVersion.incrementAndGet()
        filterRebuildDirty.set(false)
        textAreaOrigin.setAutoScroll(true)
        textAreaFilter.setAutoScroll(true)
        textAreaOrigin.setAutoScroll(true)
        textAreaFilter.setAutoScroll(true)
        statusIndicator?.setNormal()
        highlighter?.setPatternText(tfKeyWord.text ?: "")
        highlighter?.resetTracking()
        filterHighlighter?.setPatternText(tfKeyWord.text ?: "")
        filterHighlighter?.resetTracking()

        serialReadService = SerialReadService(
            cbSerialList.selectedPort,
            textAreaOrigin,
            cbTimeDisplay.selectedProperty(),
            cbHexDisplay.selectedProperty(),
            getReceiveTimeoutMs()
        ) { highlighter?.schedule() }.also { service ->
            service.setInternalAppendEnabled(false)
            service.setOnRecvBytesChanged { bytes ->
                Platform.runLater {
                    lbRecvBytes.text = formatBytes(recvBytesBase + bytes)
                }
            }
            service.setOnDisplayLineReceived { line ->
                enqueueDisplayLine(line)
                appendAutoSave(line)
            }
            service.start()
        }

        if (AutoSaveService.isAutoSaveEnabled()) {
            autoSaveService?.restart()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun initBautRateComboBoxAction() {
        val valueProperty = cbBautRateList.valueProperty() as ObservableValue<Any?>
        valueProperty.addListener { _: ObservableValue<out Any?>?, _: Any?, newVal: Any? ->
            val baudRate = parseBaudRateValue(newVal, serialPortSettings.baudRate) ?: return@addListener
            if (newVal !is Int) {
                Platform.runLater { cbBautRateList.value = baudRate }
                return@addListener
            }
            serialPortSettings.baudRate = baudRate
            cbSerialList.setSerialPortSettings(serialPortSettings)
            ConfigManager.putObject(serialSettingsKey(), serialPortSettings)
            onBaudRateChanged()
        }
    }

    private fun onBaudRateChanged() {
        if (!cbSerialList.isActive) {
            return
        }
        closeSelectSerial()
        cbSerialList.setTimeoutMillis(getReceiveTimeoutMs())
        cbSerialList.openSelectedSerial()
    }

    private fun getReceiveTimeoutMs(): Int {
        val rawTimeout = ConfigManager.get(
            ConfigManager.KEY_RECEIVE_TIMEOUT_MS,
            ConfigManager.DEFAULT_RECEIVE_TIMEOUT_MS.toString()
        )
        return try {
            val timeout = rawTimeout.toInt()
            if (timeout > 0) timeout else ConfigManager.DEFAULT_RECEIVE_TIMEOUT_MS
        } catch (_: NumberFormatException) {
            ConfigManager.DEFAULT_RECEIVE_TIMEOUT_MS
        }
    }

    private fun closeSelectSerial() {
        recvBytesBase += serialReadService?.getRecvBytesCount() ?: 0L
        serialReadService?.cancel()
        serialReadService = null
        autoSaveService?.flush()
        cbSerialList.closeSelectSerial()
    }

    private fun initStatusIndicator() {
        Platform.runLater {
            val parent = lbRecvBytes.parent
            if (parent is HBox) {
                if (statusIndicator == null) {
                    statusIndicator = StatusIndicator()
                }
                val index = parent.children.indexOf(lbRecvBytes)
                if (index >= 0 && !parent.children.contains(statusIndicator)) {
                    parent.children.add(index, statusIndicator)
                    parent.children.add(index + 1, Label("  "))
                }
            }
        }
    }

    private fun initDisplayBuffers() {
        val capacityBytes = getConfiguredBufferCapacityBytes()
        originBuffer.setCapacity(capacityBytes)
        filterBuffer.setCapacity(capacityBytes)
        originBuffer.setOverflowListener { isOverflow ->
            Platform.runLater {
                statusIndicator?.setOverflow(isOverflow)
            }
        }
    }

    private fun getConfiguredBufferCapacityBytes(): Long {
        val size = MainController.getBufferCapacity()
        val unit = MainController.getBufferCapacityUnit()
        return if (unit.equals("KB", ignoreCase = true)) {
            size * 1024L
        } else {
            size * 1024L * 1024L
        }
    }

    private fun initAutoSaveService() {
        autoSaveService = AutoSaveService()
        if (AutoSaveService.isAutoSaveEnabled()) {
            autoSaveService?.start()
        }
    }

    fun updateAutoSaveService(enabled: Boolean) {
        if (enabled) {
            if (autoSaveService?.state != javafx.concurrent.Worker.State.RUNNING) {
                autoSaveService?.restart()
            }
        } else {
            autoSaveService?.cancel()
        }
    }

    fun updateBufferCapacity(capacityBytes: Long) {
        runOnFx {
            originBuffer.setCapacity(capacityBytes)
            filterBuffer.setCapacity(capacityBytes)
            textAreaOrigin.setLogLines(originBuffer.snapshot(), shouldShowTimestamp(), shouldShowDataType())
            restoreSourceHighlight()
            val filterLines = filterBuffer.snapshot()
            setFilterVisibleLines(filterLines)
            textAreaFilter.setLogLines(filterLines, shouldShowTimestamp(), shouldShowDataType())
            refreshFilterKeywordHighlight()
            highlighter?.resetTracking()
            if (textAreaOrigin.isAutoScroll) {
                textAreaOrigin.restoreAutoScrollToEnd()
            }
            if (textAreaFilter.isAutoScroll) {
                textAreaFilter.restoreAutoScrollToEnd()
            }
            requestFilterRebuild()
        }
    }

    fun dispose() {
        updateAutoSaveService(false)
        closeSelectSerial()
        filterRebuildExecutor.shutdownNow()
    }

    fun getOriginData(): String {
        return textAreaOrigin.text ?: ""
    }

    override fun provideZipEntries(): Map<String, String> {
        val entries = LinkedHashMap<String, String>()
        val originData = textAreaOrigin.text
        if (!originData.isNullOrEmpty()) {
            val name = lbSerialName.text?.takeIf { it.isNotBlank() } ?: "接收模式"
            entries[name] = originData
        }
        val filterData = textAreaFilter.text
        if (!filterData.isNullOrEmpty()) {
            val name = (lbSerialName.text?.takeIf { it.isNotBlank() } ?: "接收模式") + "_过滤窗口"
            entries[name] = filterData
        }
        return entries
    }

    private fun initBautRateList() {
        val baudRates = FXCollections.observableArrayList(
            1200, 2400, 4800, 9600, 38400, 57600, 115200, 230400, 1500000, 2000000, 3000000
        )
        cbBautRateList.isEditable = false
        cbBautRateList.items = baudRates
        cbBautRateList.converter = object : StringConverter<Int>() {
            override fun toString(value: Int?): String = value?.toString() ?: ""
            override fun fromString(string: String?): Int {
                return string?.trim()?.toIntOrNull() ?: serialPortSettings.baudRate
            }
        }
        cbBautRateList.isEditable = true
        val baudRate = serialPortSettings.baudRate
        cbBautRateList.value = baudRate
    }

    private fun parseBaudRateValue(value: Any?, fallback: Int): Int? {
        return when (value) {
            is Int -> if (value > 0) value else fallback
            is String -> value.trim().toIntOrNull()?.takeIf { it > 0 } ?: fallback
            null -> null
            else -> fallback
        }
    }

    fun setSerialName(serialName: String?) {
        lbSerialName.text = serialName
    }

    fun setKeyLastSerial(keyLastSerial: String?) {
        this.keyLastSerial = keyLastSerial
        applyPersistedState()
    }

    fun persistFormStateToConfig() {
        ConfigManager.put(formKey("hexDisplay"), cbHexDisplay.isSelected.toString())
        ConfigManager.put(formKey("timeDisplay"), cbTimeDisplay.isSelected.toString())
        ConfigManager.put(formKey("highlightKeyword"), cbHighlightKeyword.isSelected.toString())
        ConfigManager.put(formKey("keyword"), tfKeyWord.text ?: "")
        serialPortSettings.baudRate = UIUtil.getSelectedInt(cbBautRateList, serialPortSettings.baudRate)
        ConfigManager.putObject(serialSettingsKey(), serialPortSettings)
    }

    private fun enqueueDisplayLine(line: BufferedDisplayLine) {
        pendingDisplayLines.offer(line)
        scheduleUiFlush()
    }

    private fun appendAutoSave(line: BufferedDisplayLine) {
        val logData = line.render(shouldShowTimestamp(), shouldShowDataType()).trimEnd('\n', '\r')
        if (logData.isNotEmpty()) {
            autoSaveService?.appendData(logData)
        }
    }

    private fun scheduleUiFlush() {
        if (!uiFlushQueued.compareAndSet(false, true)) {
            return
        }
        Platform.runLater {
            try {
                flushPendingLines()
            } finally {
                uiFlushQueued.set(false)
                if (pendingDisplayLines.isNotEmpty()) {
                    scheduleUiFlush()
                }
            }
        }
    }

    private fun flushPendingLines() {
        val lines = ArrayList<BufferedDisplayLine>()
        while (true) {
            val line = pendingDisplayLines.poll() ?: break
            lines.add(line)
        }
        if (lines.isEmpty()) {
            return
        }

        val originRemovedLines = ArrayList<BufferedDisplayLine>()
        val originBatch = ArrayList<BufferedDisplayLine>(lines.size)
        val keywords = parseKeywords(tfKeyWord.text)
        val filterActive = keywords.isNotEmpty()
        val rebuildingFilter = filterRebuildRunning.get()
        val filterRemovedLines = ArrayList<BufferedDisplayLine>()
        val filterBatch = ArrayList<BufferedDisplayLine>()

        for (line in lines) {
            val sourceLine = line.withSourceOrdinal(nextSourceOrdinal++)
            val originResult = originBuffer.append(sourceLine)
            originRemovedLines.addAll(originResult.removedLines)
            originBatch.add(originResult.appendedLine)

            if (!filterActive) {
                continue
            }
            if (rebuildingFilter) {
                filterRebuildDirty.set(true)
                continue
            }
            if (sourceLine.matchesAny(keywords)) {
                val filterResult = filterBuffer.append(sourceLine)
                filterRemovedLines.addAll(filterResult.removedLines)
                filterBatch.add(filterResult.appendedLine)
            }
        }

        val originBatchStart = originBatch.first().sourceOrdinal
        val originViewRemovals = originRemovedLines.filter { it.sourceOrdinal < originBatchStart }
        val originFirstRetained = originBuffer.firstLine()?.sourceOrdinal ?: Long.MAX_VALUE
        val originViewBatch = originBatch.dropWhile { it.sourceOrdinal < originFirstRetained }
        applyAppend(
            textAreaOrigin, originViewBatch, originViewRemovals,
            if (cbHighlightKeyword.isSelected) highlighter else null
        )
        restoreSourceHighlight()

        if (!filterActive) {
            if (filterBuffer.size() > 0 || textAreaFilter.text?.isNotEmpty() == true) {
                val wasAutoScroll = textAreaFilter.isAutoScroll
                filterBuffer.clear()
                filterHighlighter?.invalidateFullHighlight()
                textAreaFilter.setText("")
                textAreaFilter.setAutoScroll(wasAutoScroll)
            }
            setFilterVisibleLines(emptyList())
        } else if (rebuildingFilter) {
            filterRebuildDirty.set(true)
        } else {
            val filterBatchStart = filterBatch.firstOrNull()?.sourceOrdinal ?: Long.MAX_VALUE
            val filterViewRemovals = filterRemovedLines.filter { it.sourceOrdinal < filterBatchStart }
            val filterFirstRetained = filterBuffer.firstLine()?.sourceOrdinal ?: Long.MAX_VALUE
            val filterViewBatch = filterBatch.dropWhile { it.sourceOrdinal < filterFirstRetained }
            applyAppend(
                textAreaFilter, filterViewBatch, filterViewRemovals,
                if (cbHighlightKeyword.isSelected) filterHighlighter else null
            )
            appendFilterVisibleLines(filterViewBatch, filterViewRemovals.size)
        }
    }

    private fun applyAppend(
        area: MyStyleClassedTextArea,
        batch: List<BufferedDisplayLine>,
        removedLines: List<BufferedDisplayLine>,
        areaHighlighter: InlineCssRegexHighlighter?
    ) {
        val removedChars = removedLines.sumOf { it.getRenderedCharLength(shouldShowTimestamp(), shouldShowDataType()) }
        if (removedChars > 0) {
            if (area === textAreaFilter) {
                areaHighlighter?.invalidateFullHighlight()
            }
            val currentLength = area.area.length
            area.replaceText(0, removedChars.coerceAtMost(currentLength), "")
        }
        if (batch.isEmpty()) {
            if (removedChars > 0 && area === textAreaFilter) {
                areaHighlighter?.highlightAllAsync()
            }
            return
        }

        val start = area.area.length
        area.appendLogLines(batch, shouldShowTimestamp(), shouldShowDataType())
        val end = area.area.length
        areaHighlighter?.highlightNewAppend(start, end)
        if (removedChars > 0 && area === textAreaFilter) {
            areaHighlighter?.highlightAllAsync()
        }
        if (area.isAutoScroll) {
            area.restoreAutoScrollToEnd()
        }
    }

    private fun refreshFilterKeywordHighlight() {
        filterHighlighter?.invalidateFullHighlight()
        if (cbHighlightKeyword.isSelected) {
            filterHighlighter?.highlightAllAsync()
        }
    }

    private fun requestFilterRebuild() {
        runOnFx {
            flushPendingLines()
            val version = filterRebuildVersion.incrementAndGet()
            val keywords = parseKeywords(tfKeyWord.text)
            if (keywords.isEmpty()) {
                filterRebuildDirty.set(false)
                filterBuffer.clear()
                setFilterVisibleLines(emptyList())
                filterHighlighter?.invalidateFullHighlight()
                val wasAutoScroll = textAreaFilter.isAutoScroll
                textAreaFilter.setText("")
                textAreaFilter.setAutoScroll(wasAutoScroll)
                return@runOnFx
            }
            startFilterRebuild(version, keywords)
        }
    }

    private fun startFilterRebuild(version: Long, keywords: List<String>) {
        if (!filterRebuildRunning.compareAndSet(false, true)) {
            filterRebuildDirty.set(true)
            return
        }

        val snapshot = originBuffer.snapshot()
        filterRebuildExecutor.execute {
            val matched = ArrayList<BufferedDisplayLine>()
            for (line in snapshot) {
                if (line.matchesAny(keywords)) {
                    matched.add(line)
                }
            }

            Platform.runLater {
                try {
                    val currentKeywords = parseKeywords(tfKeyWord.text)
                    if (version == filterRebuildVersion.get() && currentKeywords == keywords) {
                        filterBuffer.replaceAll(matched)
                        val visibleLines = filterBuffer.snapshot()
                        setFilterVisibleLines(visibleLines)
                        textAreaFilter.setLogLines(visibleLines, shouldShowTimestamp(), shouldShowDataType())
                        refreshFilterKeywordHighlight()
                        if (textAreaFilter.isAutoScroll) {
                            textAreaFilter.restoreAutoScrollToEnd()
                        }
                    } else {
                        filterRebuildDirty.set(true)
                    }
                } finally {
                    filterRebuildRunning.set(false)
                    if (filterRebuildDirty.getAndSet(false) || version != filterRebuildVersion.get()) {
                        requestFilterRebuild()
                    }
                }
            }
        }
    }

    private fun parseKeywords(rawKeywords: String?): List<String> {
        if (rawKeywords.isNullOrBlank()) {
            return emptyList()
        }
        val parts = rawKeywords.split("\\|".toRegex())
        val keywords = ArrayList<String>(parts.size)
        for (part in parts) {
            val keyword = part.trim()
            if (keyword.isNotEmpty()) {
                keywords.add(keyword)
            }
        }
        return keywords
    }

    private fun refreshRenderedAreas() {
        runOnFx {
            flushPendingLines()
            textAreaOrigin.setLogLines(originBuffer.snapshot(), shouldShowTimestamp(), shouldShowDataType())
            restoreSourceHighlight()
            if (textAreaOrigin.isAutoScroll) {
                textAreaOrigin.restoreAutoScrollToEnd()
            }
            textAreaFilter.setLogLines(filterBuffer.snapshot(), shouldShowTimestamp(), shouldShowDataType())
            refreshFilterKeywordHighlight()
            if (textAreaFilter.isAutoScroll) {
                textAreaFilter.restoreAutoScrollToEnd()
            }
            requestFilterRebuild()
        }
    }

    private fun shouldShowTimestamp(): Boolean = cbTimeDisplay.isSelected

    private fun shouldShowDataType(): Boolean = cbHexDisplay.isSelected

    private fun runOnFx(runnable: () -> Unit) {
        if (Platform.isFxApplicationThread()) {
            runnable()
        } else {
            Platform.runLater(runnable)
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "${bytes}(0)B"
            bytes < 1024 * 1024 -> String.format("%d(%.1fK)B", bytes, bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format("%d(%.1fM)B", bytes, bytes / (1024.0 * 1024.0))
            else -> String.format("%d(%.1fG)B", bytes, bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
