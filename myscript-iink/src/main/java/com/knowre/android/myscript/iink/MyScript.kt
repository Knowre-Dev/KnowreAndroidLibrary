package com.knowre.android.myscript.iink

import com.google.gson.GsonBuilder
import com.knowre.android.myscript.iink.jiix.Jiix
import com.myscript.iink.ContentPackage
import com.myscript.iink.ContentPart
import com.myscript.iink.Editor
import com.myscript.iink.Engine
import com.myscript.iink.IEditorListener
import com.myscript.iink.MimeType
import com.myscript.iink.PointerTool
import com.myscript.iink.uireferenceimplementation.InputController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.properties.Delegates


internal class MyScript(
    packageFolder: File,
    private val engine: Engine,
    private val inputController: InputController,
    private val editor: Editor,
    private val mathGrammarLoader: MathGrammarLoader,
    private val scope: CoroutineScope
) : MyScriptApi {

    override var isAutoConvertEnabled: Boolean = true

    override var theme: String by Delegates.observable("") { _, _, new ->
        editor.theme = new
    }

    /**
     * 참고 : 현재 앱에서는 [ToolType.HAND], [ToolFunction.DRAWING] 만 사용 중이다.
     */
    override var tool: MyScriptApi.Tool by Delegates.observable(MyScriptApi.Tool.DEFAULT) { _, _, _ ->
        when (tool.toolType) {
            ToolType.PEN -> inputController.inputMode = DRAWING_OR_ERASING_BY_PEN_BUT_GESTURE_BY_HAND
            ToolType.HAND -> inputController.inputMode = DRAWING_OR_ERASING_ONLY
        }

        editor.toolController.setToolForType(tool.toolType.toPointerType, tool.toolFunction.toPointerTool)
    }

    /**
     * 0xFF0000(RED)의 예시와 같이 RGB 를 표현하는 수로 값을 넣어줘야 한다.
     * 참고 : 현재 앱에서는 펜 색 변경을 사용하고 있지 않다.
     */
    override var penColor: Int by Delegates.observable(0) { _, _, new ->
        runCatching {
            editor.toolController
                .setToolStyle(PointerTool.PEN, style(colorValue((new.opaque.iinkColor))))
        }
            .onFailure { /** if failure, a pointer event sequence is in progress, not allowed to re-configure or change tool, currently do nothing */ }
    }

    override val currentLatex: String
        get() = editor.latex()

    override val jiixJson: String
        get() = editor.export_(null, MimeType.JIIX)

    override val isIdle: Boolean
        get() = editor.isIdle

    override val canUndo: Boolean
        get() = editor.canUndo()

    override val canRedo: Boolean
        get() = editor.canRedo()

    private val strokeInterpretListeners = mutableListOf<MyScriptInterpretListener>()

    private var contentPackage: ContentPackage = engine.createPackage(packageFolder)
    private var contentPart: ContentPart = contentPackage.createPart(MATH_PART_NAME)
        set(value) {
            contentPackage.removePart(field)
            field.close()
            editor.part = value
            lastInterpretedLaTex = ""
            field = value
        }

    private var lastInterpretedLaTex: String = ""

    private var convertingJob: Job? = null

    private val shouldAutoConvert
        get() = isAutoConvertEnabled && !shouldPreventAutoConvertTemporarily

    /**
     * 현재 마이스크립트는 touch up 하면 자동으로 컨버팅 해주는데, 이는 undo, redo 시에도 마찬가지이다.
     * undo redo 시에 자동으로 컨버팅하면, 빠르게 undo redo 를 실행할 시 제대로 동작하지 않는 이슈가 발생한다.
     * 때문에, 이 변수로 undo redo 로 인한 [IEditorListener.contentChanged] 발생 시 자동 컨버팅을 하지 않도록 조절 한다.
     */
    private var shouldPreventAutoConvertTemporarily: Boolean = false

    private val gson = GsonBuilder().create()

    init {
        with(editor) {
            addListener(
                contentChanged = { _, _ ->
                    /**
                     * 스트록이 변화해 [ContentChanged] 가 불렸는데, 현재의 latex 가 마지막으로 인식된 latex 와 값이 같으면, converting 작업을 따로 하지 않아야 한다.
                     * 원래는 이와 같은 처리가 없어도 보통 문제가 없으나, 마이스크립트가 인식하기 애매한 스트록을 인식 시킬 경우,
                     * (예, "2 > 3" 처럼 좌, 우 항 모두 존재하는게 아니라 "> 3" 과 같이 우항만 존재하는 스트록)
                     * [ContentChanged] 가 계속해서 여러번 불리거나, 컨버팅된 글자에 이상현상이 생기는 등 사이드 이펙트가 발생한다.
                     */
                    editor.latex().also {
                        if (lastInterpretedLaTex != it) {
                            lastInterpretedLaTex = it
                            scope.launch(Dispatchers.Main) {
                                onInterpreted(it)
                            }
                            convertIfNeeded()
                        }
                    }
                },
                onError = { editor, blockId, error, message ->
                    strokeInterpretListeners.forEach {
                        it.onInterpretError(editor, blockId, error, message)
                    }
                }
            )
            part = contentPart
        }

        with(inputController) {
            inputMode = DRAWING_OR_ERASING_ONLY
            setOnTouchListener { _, _ ->
                shouldPreventAutoConvertTemporarily = false
            }
        }
    }

    override fun addListener(listener: MyScriptInterpretListener) {
        strokeInterpretListeners.add(listener)
    }

    override fun removeListener(listener: MyScriptInterpretListener) {
        strokeInterpretListeners.remove(listener)
    }

    override fun getJiix(): Jiix =
        editor.export_(null, MimeType.JIIX)
            .run { gson.fromJson(this, Jiix::class.java) }

    override fun undo() {
        shouldPreventAutoConvertTemporarily = true
        editor.undo()
    }

    override fun redo() {
        shouldPreventAutoConvertTemporarily = true
        editor.redo()
    }

    /**
     * 그려진 스트록을 모두 지우고, 연결된 답칸도 비우도록 [onInterpreted] 로 "" 를 알린다.
     *
     * [keepRedoUndoStack] 가 false 면 undo/redo 스택도 비운다. 다른 답칸으로 옮긴 뒤 undo 했을 때
     * 이전 칸의 필기가 되살아나지 않게 하기 위함이다.
     *
     * iink 3.0.2 의 [Editor] 에는 스택을 비우는 API 가 없어 [contentPart] 를 통째로 교체했었다.
     * part 교체는 무거워서 답칸 탭마다 호출되면 연타 시 수초간 화면이 먹통이 됐다.
     * iink 4.5 에서 추가된 [Editor.clearUndoRedoStack] 으로 대체한다.
     * → iink 를 3.0.2 로 되돌리면 컴파일되지 않으므로 이 함수도 함께 되돌려야 한다.
     *
     * - [Editor.clear] 자체가 undo 스택에 쌓일 수 있으므로, 스택은 clear 다음에 비운다.
     * - [Editor.clear] 는 contentChanged 를 일으킨다. [lastInterpretedLaTex] 를 미리 "" 로 맞춰 두어
     *   그 콜백에서 "" 를 한 번 더 알리거나 빈 내용을 변환 예약하는 중복을 막는다.
     * - 그래서 비어 있던 패드라도 답칸은 확실히 비워지도록 [onInterpreted] 는 직접 호출한다.
     *   [padOnly] 가 true 면 패드만 비우고 답칸은 그대로 둔다.
     */
    override fun eraseAll(keepRedoUndoStack: Boolean, padOnly: Boolean) {
        /*
         * 패드만 지울 때, 마지막으로 관찰한 값과 다른 인식 결과가 있으면 삭제를 보류한다.
         *
         * contentChanged 는 엔진 작업 스레드에서 불리고, iink 는 isIdle 이 true 가 되기 전에 그 콜백이 끝난다고 보장하지 않는다.
         * 예) "2" 다음 "x" 를 쓰자마자 키보드 칸으로 이동 → hide(animate = false) 라 다음 프레임에 여기로 온다.
         *   1. [엔진] x 인식 완료, isIdle = true. 아직 contentChanged 전 (lastInterpretedLaTex = "2")
         *   2. [Main] 호출부 isIdle 검사 통과 → 이 조건 없이 지우면 lastInterpretedLaTex = "", 스트록 삭제
         *   3. [엔진] contentChanged → latex() 가 "" 라 "" == "" 로 무시 → 답칸에 "2" 가 남고 x 가 사라진다.
         * 이 조건이 있으면 2 에서 latex() = "2x" ≠ "2" 라 돌아가고, 3 에서 "2x" 가 답칸에 간다.
         * 패드는 다음 show 의 eraseAll 이 지운다.
         *
         * 값이 같으면 콜백이 최신 결과를 이미 처리한 것이다. Main 에 예약된 onInterpreted 는 값을 들고 있어
         * 지운 뒤에 실행돼도 답칸에 정상 반영되고, 패드가 닫혀 있어 그 사이 새 필기도 없다.
         * 아직 인식 중이면 latex() 도 이전 값이라 이 조건을 통과하므로, 그 경우는 호출부의 isIdle 검사가 막는다.
         */
        if (padOnly && editor.latex() != lastInterpretedLaTex) return
        lastInterpretedLaTex = ""
        // 휴지통이나 답칸 탭은 클릭 예약·웹뷰를 거쳐 늦게 도착해, 그 사이 다음 획이 시작돼 있을 수 있다.
        // iink 는 획이 진행 중이면 clear 에서 예외를 던지므로 먼저 취소한다.
        editor.pointerCancel(ALL_POINTERS)
        editor.clear()
        if (!keepRedoUndoStack) {
            editor.clearUndoRedoStack()
        }
        if (!padOnly) {
            onInterpreted("")
        }
    }

    override fun convert() {
        convertingJob?.cancel()
        runCatching {
            editor.let { it.convert(null, it.getSupportedTargetConversionStates(null)[0]) }
        }
    }

    override fun import(jiix: Jiix) {
        import(gson.toJson(jiix))
    }

    override fun import(json: String) {
        try {
            editor.import_(MimeType.JIIX, json, null)
        } catch (e: Exception) {
            strokeInterpretListeners.forEach {
                it.onImportError()
            }
        }
    }

    /**
     * Math grammar 를 [byteArray] 로 변경한 후 현재 part 를 닫고 새로운 part 를 만들어 할당한다.
     *
     * [MathGrammarLoader.load] 에서 math config 파일을 변경해 그래머를 변경하게 되는데,
     * math config 는 [ContentPart] 가 [ContentPackage] 에 할당되기 전에 한번 설정되면,
     * 그 이후에는 새로운 [contentPart] 를 만들어 붙이지 않는 이상 다이나믹하게 변경이 불가능하다.
     * 때문에 config 가 변경될 경우 부득이하게(그래머 변경은 config 변경을 필요로한다.),
     * 현재 [ContentPart] 를 close 하고 새로운 [ContentPart] 를 만들어 [ContentPackage] 에 붙혀야 한다.
     *
     * @param grammarName 확장자(.res)를 제외한 그래머 이름
     * @param byteArray 그래머 파일의 byte 값
     *
     * @see contentPart
     * @see [MathGrammarLoader.load]
     */
    override fun loadMathGrammar(grammarName: String, byteArray: ByteArray) {
        mathGrammarLoader.load("$grammarName.res", byteArray)
        contentPart = contentPackage.createPart(MATH_PART_NAME)
    }

    override fun close() {
        contentPart.close()
        contentPackage.close()
        editor.renderer.close()
        editor.close()
        engine.close()
        convertingJob?.cancel()
    }

    private fun onInterpreted(latex: String) {
        strokeInterpretListeners.forEach {
            it.onInterpreted(latex)
        }
    }

    private fun convertIfNeeded() {
        convertingJob?.cancel()
        if (shouldAutoConvert) {
            convertingJob = scope.launch {
                delay(CONVERT_STANDBY_DELAY)
                convert()
            }
        }
    }

    companion object {
        /**
         * force pen 으로 설정해야 pen 이든 touch 이든지 상관없이 drawing/erasing 을 할 수 있게 된다. force pen 이라고해서 pen 으로만 drawing/erasing 한다라고 생각하면 안된다.
         * force pen 은 drawing/erasing 모드 force touch 는 drawing 이 아니라 gesture detecting 모드라고 생각하면 된다.
         * 참고 : pen 으로 drawing 할지 touch 로 drawing 할지는 editor.toolController.setToolForType(..) 로 설정한다.
         */
        private const val DRAWING_OR_ERASING_ONLY = InputController.INPUT_MODE_FORCE_PEN

        /**
         * AUTO 일 경우 pen 으로 터치할 경우 force pen(drawing mode) 이되고 손으로 터치 할 경우 force touch(gesture detecting mode) 가 된다.
         * (참고 : 현재 앱에서는 이 상태를 사용하지 않지만. 기능 자체는 넣어 두었다.)
         */
        private const val DRAWING_OR_ERASING_BY_PEN_BUT_GESTURE_BY_HAND = InputController.INPUT_MODE_AUTO

        /**
         * [ContentPart] 를 어떤 Type 의 마이스크립트 기능으로 사용할지를 나타낸다. 이는 변경되면 안된다.
         * 미리 정의된 Text, Math, Drawing, Diagram, Raw Content, Text Document 중 하나여야하며 우리 앱에서는 Math 만 사용한다.
         */
        private const val MATH_PART_NAME = "Math"

        /**
         * 컨버팅 딜레이를 주지 않으면 (, {, [ 같은 괄호를 작성했을 때 1, c, < 와 같은 잘못된 문자로 바로 컨버팅되기 때문에 일정 딜레이를 준다.
         * (위 괄호들은 양쪽 쌍으로 작성한 후 컨버팅해야 제대로 인식된다.)
         */
        private const val CONVERT_STANDBY_DELAY: Long = 200

        /** [Editor.pointerCancel] 에서 진행 중인 모든 포인터를 뜻하는 값. */
        private const val ALL_POINTERS = -1
    }
}