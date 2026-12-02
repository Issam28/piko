package app.crimera.patches.newx.timeline

import app.crimera.bytecode.Target
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.OBJECT_MOVE_OPCODES
import app.crimera.patches.common.destinationRegisterOrNull
import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.models.newXTimelineModelAdapterPatch
import app.crimera.patches.newx.models.patchBridge
import app.crimera.patches.newx.models.patchObjectAccessorGetter
import app.crimera.patches.newx.models.readModelAccessor
import app.crimera.patches.newx.models.requireBridge
import app.crimera.patches.newx.models.requireSingle
import app.crimera.patches.newx.models.resolveFieldAccessor
import app.crimera.patches.newx.models.resolvedNewXTimelineModels
import app.crimera.patches.newx.timeline.postfilter.fieldForToStringLabelThroughAppendHelper
import app.crimera.patches.newx.utils.Constants.TIMELINE_FILTER_DESCRIPTOR
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val STRING_BUILDER_DESCRIPTOR = "Ljava/lang/StringBuilder;"
private const val BOOLEAN_OBJECT_DESCRIPTOR = "Ljava/lang/Boolean;"
private const val BOOLEAN_VALUE_METHOD = "Ljava/lang/Boolean;->booleanValue()Z"

private const val NULL_RESULT_LABEL = "cond_null"
private const val FALSE_RESULT_LABEL = "cond_false"

private object ExploreUrtTimelineTrendModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/timelines/items/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("UrtTimelineTrend(timelineTrend=")),
)

private object ExploreTimelineTrendModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("TimelineTrend(thumbnailImageUrl="), string(", isAiTrend=")),
)

private object ExploreUrtTimelineLabelModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/timelines/items/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("UrtTimelineLabel(timelineLabel=")),
)

private object ExploreTimelineLabelModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("TimelineLabel(header=")),
)

private object ExploreUrtTimelineCursorModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/timelines/items/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("UrtTimelineCursor(timelineCursor=")),
)

private object ExploreUrtTimelinePivotModelFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/timelines/items/",
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("UrtTimelinePivot(timelinePivot=")),
)

internal data class ResolvedExploreTimelineModels(
    val timelineItemInterfaceDescriptor: String,
    val timelineItemEntryIdGetter: MethodReference,
    val timelineItemClientEventInfoGetter: MethodReference,
    val clientEventInfoDescriptor: String,
    val clientEventInfoComponentField: FieldReference,
    val urtTrendDescriptor: String,
    val urtTrendModelField: FieldReference,
    val trendDescriptor: String,
    val trendIsAiField: FieldReference,
    val moduleHeaderDescriptor: String,
    val moduleHeaderTextField: FieldReference,
    val urtLabelDescriptor: String,
    val urtLabelModelField: FieldReference,
    val labelDescriptor: String,
    val labelHeaderField: FieldReference,
    val urtCursorDescriptor: String,
    val urtPivotDescriptor: String,
)

/**
 * Patches Explore timeline-item bridges on {@code NewXTimelineFilter} independently of
 * {@code newXTimelineAdModelAdapterPatch} so Explore content filters work whether or not
 * {@code NewX: Remove ads} is selected.
 */
internal val newXExploreTimelineModelAdapterPatch =
    patch(default = false) {
        dependsOn(newXTimelineModelAdapterPatch)

        execute {
            val baseModels = resolvedNewXTimelineModels()
            val moduleClass =
                classDefByOrNull(baseModels.moduleDescriptor)
                    ?: throw PatchException("NewX timeline module class was not found: ${baseModels.moduleDescriptor}")
            val postClass =
                classDefByOrNull(baseModels.postDescriptor)
                    ?: throw PatchException("NewX timeline post class was not found: ${baseModels.postDescriptor}")
            val moduleHeaderClass =
                classDefByOrNull(baseModels.moduleHeaderField.type)
                    ?: throw PatchException("NewX module header class was not found: ${baseModels.moduleHeaderField.type}")
            val urtTrendMatch = ExploreUrtTimelineTrendModelFingerprint.requireSingle("Explore URT trend item model")
            val trendMatch = ExploreTimelineTrendModelFingerprint.requireSingle("Explore trend model")
            val urtLabelMatch = ExploreUrtTimelineLabelModelFingerprint.requireSingle("Explore URT label item model")
            val labelMatch = ExploreTimelineLabelModelFingerprint.requireSingle("Explore label model")
            val urtCursorMatch = ExploreUrtTimelineCursorModelFingerprint.requireSingle("Explore URT cursor item model")
            val urtPivotMatch = ExploreUrtTimelinePivotModelFingerprint.requireSingle("Explore URT pivot item model")

            val exploreModels =
                resolveExploreTimelineModels(
                    moduleClass = moduleClass,
                    postClass = postClass,
                    clientEventInfoDescriptor = baseModels.clientEventInfoDescriptor,
                    clientEventInfoComponentField = baseModels.clientEventInfoComponentField,
                    moduleHeaderClass = moduleHeaderClass,
                    urtTrendClass = urtTrendMatch.originalClassDef,
                    trendClass = trendMatch.originalClassDef,
                    urtLabelClass = urtLabelMatch.originalClassDef,
                    labelClass = labelMatch.originalClassDef,
                    urtCursorClass = urtCursorMatch.originalClassDef,
                    urtPivotClass = urtPivotMatch.originalClassDef,
                    classByType = ::classDefByOrNull,
                )
            patchExploreTimelineModelBridges(exploreModels)
        }
    }

internal fun resolveExploreTimelineModels(
    moduleClass: ClassDef,
    postClass: ClassDef,
    clientEventInfoDescriptor: String,
    clientEventInfoComponentField: FieldReference,
    moduleHeaderClass: ClassDef,
    urtTrendClass: ClassDef,
    trendClass: ClassDef,
    urtLabelClass: ClassDef,
    labelClass: ClassDef,
    urtCursorClass: ClassDef,
    urtPivotClass: ClassDef,
    classByType: (String) -> ClassDef?,
): ResolvedExploreTimelineModels {
    val sharedItemInterfaces =
        moduleClass.interfaces.map(CharSequence::toString).filter { iface ->
            postClass.interfaces.any { postIface -> postIface.toString() == iface }
        }
    val timelineItemInterfaceDescriptor =
        requireExactlyOne(
            "NewX shared UrtTimelineItem interface between ${moduleClass.type} and ${postClass.type}",
            sharedItemInterfaces,
        )
    val timelineItemInterface =
        classByType(timelineItemInterfaceDescriptor)
            ?: throw PatchException("NewX UrtTimelineItem interface was not found: $timelineItemInterfaceDescriptor")
    if (!AccessFlags.INTERFACE.isSet(timelineItemInterface.accessFlags)) {
        throw PatchException("NewX UrtTimelineItem type is not an interface: $timelineItemInterfaceDescriptor")
    }
    val timelineItemEntryIdGetter =
        requireExactlyOne(
            "NewX UrtTimelineItem entryId getter in $timelineItemInterfaceDescriptor",
            timelineItemInterface.methods.filter { method ->
                !AccessFlags.STATIC.isSet(method.accessFlags) &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == STRING_DESCRIPTOR
            },
        )
    val timelineItemClientEventInfoGetter =
        requireExactlyOne(
            "NewX UrtTimelineItem clientEventInfo getter in $timelineItemInterfaceDescriptor",
            timelineItemInterface.methods.filter { method ->
                !AccessFlags.STATIC.isSet(method.accessFlags) &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == clientEventInfoDescriptor
            },
        )

    val urtTrendToString = requireToStringMethod(urtTrendClass, "NewX Explore UrtTimelineTrend")
    val urtTrendModelField =
        resolveToStringFieldWithOutlinedHelpers(
            urtTrendToString,
            "UrtTimelineTrend(timelineTrend=",
            classByType,
        )
    if (urtTrendModelField.type != trendClass.type) {
        throw PatchException(
            "NewX UrtTimelineTrend.timelineTrend type mismatch: field=${urtTrendModelField.type}, model=${trendClass.type}",
        )
    }

    val trendToString = requireToStringMethod(trendClass, "NewX Explore TimelineTrend")
    val trendIsAiField =
        resolveToStringFieldWithOutlinedHelpers(trendToString, ", isAiTrend=", classByType)
    if (trendIsAiField.type != BOOLEAN_OBJECT_DESCRIPTOR && trendIsAiField.type != "Z") {
        throw PatchException(
            "NewX TimelineTrend.isAiTrend expected Boolean or Z, found ${trendIsAiField.type}: $trendIsAiField",
        )
    }

    val moduleHeaderToString = requireToStringMethod(moduleHeaderClass, "NewX ModuleHeader")
    val moduleHeaderTextField =
        resolveToStringFieldWithOutlinedHelpers(
            moduleHeaderToString,
            "ModuleHeader(text=",
            classByType,
        )
    if (moduleHeaderTextField.type != STRING_DESCRIPTOR) {
        throw PatchException(
            "NewX ModuleHeader.text is not a String: $moduleHeaderTextField",
        )
    }

    val urtLabelToString = requireToStringMethod(urtLabelClass, "NewX Explore UrtTimelineLabel")
    val urtLabelModelField =
        resolveToStringFieldWithOutlinedHelpers(
            urtLabelToString,
            "UrtTimelineLabel(timelineLabel=",
            classByType,
        )
    if (urtLabelModelField.type != labelClass.type) {
        throw PatchException(
            "NewX UrtTimelineLabel.timelineLabel type mismatch: field=${urtLabelModelField.type}, model=${labelClass.type}",
        )
    }

    val labelToString = requireToStringMethod(labelClass, "NewX Explore TimelineLabel")
    val labelHeaderField =
        resolveToStringFieldWithOutlinedHelpers(
            labelToString,
            "TimelineLabel(header=",
            classByType,
        )
    if (labelHeaderField.type != STRING_DESCRIPTOR) {
        throw PatchException(
            "NewX TimelineLabel.header is not a String: $labelHeaderField",
        )
    }

    return ResolvedExploreTimelineModels(
        timelineItemInterfaceDescriptor = timelineItemInterfaceDescriptor,
        timelineItemEntryIdGetter = timelineItemEntryIdGetter,
        timelineItemClientEventInfoGetter = timelineItemClientEventInfoGetter,
        clientEventInfoDescriptor = clientEventInfoDescriptor,
        clientEventInfoComponentField = clientEventInfoComponentField,
        urtTrendDescriptor = urtTrendClass.type,
        urtTrendModelField = urtTrendModelField,
        trendDescriptor = trendClass.type,
        trendIsAiField = trendIsAiField,
        moduleHeaderDescriptor = moduleHeaderClass.type,
        moduleHeaderTextField = moduleHeaderTextField,
        urtLabelDescriptor = urtLabelClass.type,
        urtLabelModelField = urtLabelModelField,
        labelDescriptor = labelClass.type,
        labelHeaderField = labelHeaderField,
        urtCursorDescriptor = urtCursorClass.type,
        urtPivotDescriptor = urtPivotClass.type,
    )
}

private fun patchExploreTimelineModelBridges(models: ResolvedExploreTimelineModels) {
    val clientEventInfoClass = mutableClassDefBy(models.clientEventInfoDescriptor)
    val clientEventInfoComponentAccessor =
        clientEventInfoClass.resolveFieldAccessor(
            models.clientEventInfoComponentField,
            "Explore client-event-info component",
        )

    val urtTrendClass = mutableClassDefBy(models.urtTrendDescriptor)
    val urtTrendModelAccessor =
        urtTrendClass.resolveFieldAccessor(models.urtTrendModelField, "Explore URT timeline-trend model")
    val trendClass = mutableClassDefBy(models.trendDescriptor)
    val trendIsAiAccessor =
        trendClass.resolveFieldAccessor(models.trendIsAiField, "Explore timeline-trend isAiTrend flag")

    val moduleHeaderClass = mutableClassDefBy(models.moduleHeaderDescriptor)
    val moduleHeaderTextAccessor =
        moduleHeaderClass.resolveFieldAccessor(models.moduleHeaderTextField, "Explore module header text")

    val urtLabelClass = mutableClassDefBy(models.urtLabelDescriptor)
    val urtLabelModelAccessor =
        urtLabelClass.resolveFieldAccessor(models.urtLabelModelField, "Explore URT timeline-label model")
    val labelClass = mutableClassDefBy(models.labelDescriptor)
    val labelHeaderAccessor =
        labelClass.resolveFieldAccessor(models.labelHeaderField, "Explore timeline-label header text")

    val filterClass = mutableClassDefBy(TIMELINE_FILTER_DESCRIPTOR)

    val isTimelineItem = filterClass.requireBridge("isTimelineItem", OBJECT_DESCRIPTOR, "Z")
    isTimelineItem.patchBridge {
        val receiver = isTimelineItem.p0Register
        instanceOf(receiver, receiver, models.timelineItemInterfaceDescriptor)
        returnValue(receiver)
    }

    val getTimelineItemEntryId =
        filterClass.requireBridge("getTimelineItemEntryId", OBJECT_DESCRIPTOR, STRING_DESCRIPTOR)
    getTimelineItemEntryId.patchBridge {
        val receiver = getTimelineItemEntryId.p0Register
        checkCast(receiver, models.timelineItemInterfaceDescriptor)
        invokeInterface(models.timelineItemEntryIdGetter, receiver)
        moveResult(receiver, STRING_DESCRIPTOR)
        returnObject(receiver)
    }

    val getTimelineItemClientEventInfoComponent =
        filterClass.requireBridge(
            "getTimelineItemClientEventInfoComponent",
            OBJECT_DESCRIPTOR,
            STRING_DESCRIPTOR,
        )
    getTimelineItemClientEventInfoComponent.patchBridge {
        val receiver = getTimelineItemClientEventInfoComponent.p0Register
        checkCast(receiver, models.timelineItemInterfaceDescriptor)
        invokeInterface(models.timelineItemClientEventInfoGetter, receiver)
        moveResult(receiver, OBJECT_DESCRIPTOR)
        ifEqz(receiver, Target.Local(NULL_RESULT_LABEL))
        checkCast(receiver, models.clientEventInfoDescriptor)
        readModelAccessor(clientEventInfoComponentAccessor, receiver)
        returnObject(receiver)
        label(NULL_RESULT_LABEL)
        constInt(receiver, 0)
        returnObject(receiver)
    }

    val isExploreTimelineTrend =
        filterClass.requireBridge("isExploreTimelineTrend", OBJECT_DESCRIPTOR, "Z")
    isExploreTimelineTrend.patchBridge {
        val receiver = isExploreTimelineTrend.p0Register
        instanceOf(receiver, receiver, models.urtTrendDescriptor)
        returnValue(receiver)
    }

    val isExploreTrendAi = filterClass.requireBridge("isExploreTrendAi", OBJECT_DESCRIPTOR, "Z")
    isExploreTrendAi.patchBridge {
        val receiver = isExploreTrendAi.p0Register
        checkCast(receiver, models.urtTrendDescriptor)
        readModelAccessor(urtTrendModelAccessor, receiver)
        ifEqz(receiver, Target.Local(FALSE_RESULT_LABEL))
        checkCast(receiver, models.trendDescriptor)
        if (models.trendIsAiField.type == "Z") {
            readModelAccessor(trendIsAiAccessor, receiver)
            returnValue(receiver)
        } else {
            readModelAccessor(trendIsAiAccessor, receiver)
            ifEqz(receiver, Target.Local(FALSE_RESULT_LABEL))
            checkCast(receiver, BOOLEAN_OBJECT_DESCRIPTOR)
            invokeVirtual(methodReference(BOOLEAN_VALUE_METHOD), receiver)
            moveResult(receiver, "Z")
            returnValue(receiver)
        }
        label(FALSE_RESULT_LABEL)
        constInt(receiver, 0)
        returnValue(receiver)
    }

    filterClass.patchObjectAccessorGetter(
        "getModuleHeaderText",
        models.moduleHeaderDescriptor,
        moduleHeaderTextAccessor,
        STRING_DESCRIPTOR,
    )

    val isTimelineLabel = filterClass.requireBridge("isTimelineLabel", OBJECT_DESCRIPTOR, "Z")
    isTimelineLabel.patchBridge {
        val receiver = isTimelineLabel.p0Register
        instanceOf(receiver, receiver, models.urtLabelDescriptor)
        returnValue(receiver)
    }

    val getTimelineLabelHeader =
        filterClass.requireBridge("getTimelineLabelHeader", OBJECT_DESCRIPTOR, STRING_DESCRIPTOR)
    getTimelineLabelHeader.patchBridge {
        val receiver = getTimelineLabelHeader.p0Register
        checkCast(receiver, models.urtLabelDescriptor)
        readModelAccessor(urtLabelModelAccessor, receiver)
        ifEqz(receiver, Target.Local(NULL_RESULT_LABEL))
        checkCast(receiver, models.labelDescriptor)
        readModelAccessor(labelHeaderAccessor, receiver)
        returnObject(receiver)
        label(NULL_RESULT_LABEL)
        constInt(receiver, 0)
        returnObject(receiver)
    }

    val isTimelineCursor = filterClass.requireBridge("isTimelineCursor", OBJECT_DESCRIPTOR, "Z")
    isTimelineCursor.patchBridge {
        val receiver = isTimelineCursor.p0Register
        instanceOf(receiver, receiver, models.urtCursorDescriptor)
        returnValue(receiver)
    }

    val isTimelinePivot = filterClass.requireBridge("isTimelinePivot", OBJECT_DESCRIPTOR, "Z")
    isTimelinePivot.patchBridge {
        val receiver = isTimelinePivot.p0Register
        instanceOf(receiver, receiver, models.urtPivotDescriptor)
        returnValue(receiver)
    }
}

internal fun resolveToStringFieldWithOutlinedHelpers(
    method: Method,
    label: String,
    classByType: (String) -> ClassDef?,
): FieldReference =
    method.fieldForToStringLabelThroughAppendHelper(label, classByType)
        ?: method.outlinedNewStringBuilderField(label, classByType)
        ?: method.fieldForToStringLabel(label)

/**
 * Resolves a field printed immediately after [label] when R8 outlines {@code new StringBuilder(...)}
 * into a static formatter helper returning {@code StringBuilder} or {@code String}.
 */
private fun Method.outlinedNewStringBuilderField(
    label: String,
    classByType: (String) -> ClassDef?,
): FieldReference? {
    val methodImpl = implementation ?: return null
    val instructions = methodImpl.instructions.toList()

    fun definedAt(
        register: Int,
        callIndex: Int,
        matches: (Int) -> Boolean,
    ): List<Int> =
        instructions.indices.filter { index ->
            index < callIndex &&
                matches(index) &&
                (instructions[index] as? OneRegisterInstruction)?.registerA?.let { sourceReg ->
                    instructions.valueReaches(index, sourceReg, callIndex, register)
                } == true
        }

    val candidates =
        instructions.indices.flatMap { callIndex ->
            val call = instructions[callIndex]
            if (call.opcode != Opcode.INVOKE_STATIC && call.opcode != Opcode.INVOKE_STATIC_RANGE) {
                return@flatMap emptyList()
            }
            val helperRef = call.getReference<MethodReference>() ?: return@flatMap emptyList()
            if (helperRef.returnType != STRING_DESCRIPTOR &&
                helperRef.returnType != STRING_BUILDER_DESCRIPTOR
            ) {
                return@flatMap emptyList()
            }
            val helperClass = classByType(helperRef.definingClass) ?: return@flatMap emptyList()
            val helperMethod =
                requireAtMostOne(
                    "NewX outlined toString helper $helperRef",
                    helperClass.methods.filter { candidate ->
                        candidate.name == helperRef.name &&
                            candidate.returnType == helperRef.returnType &&
                            candidate.parameterTypes.map(CharSequence::toString) ==
                            helperRef.parameterTypes.map(CharSequence::toString)
                    },
                ) ?: return@flatMap emptyList()
            val appendOrder = helperMethod.newStringBuilderParameterOrder() ?: return@flatMap emptyList()
            val arguments = call.registersUsed
            val labelSlots =
                arguments.indices.filter { slot ->
                    definedAt(arguments[slot], callIndex) { index ->
                        (instructions[index].opcode == Opcode.CONST_STRING ||
                            instructions[index].opcode == Opcode.CONST_STRING_JUMBO) &&
                            instructions[index].getReference<StringReference>()?.string == label
                    }.isNotEmpty()
                }
            labelSlots.flatMap { labelSlot ->
                val orderPos = appendOrder.indexOf(labelSlot)
                if (orderPos < 0) return@flatMap emptyList()
                val fieldSlot = appendOrder.getOrNull(orderPos + 1) ?: return@flatMap emptyList()
                val fieldArgRegister = arguments.getOrNull(fieldSlot) ?: return@flatMap emptyList()
                definedAt(fieldArgRegister, callIndex) { index ->
                    instructions[index].opcode in FIELD_READ_OPCODES &&
                        instructions[index].getReference<FieldReference>()?.definingClass == definingClass
                }.mapNotNull { index ->
                    instructions[index].getReference<FieldReference>()
                }
            }
        }.distinctBy { field -> field.toString() }

    return requireAtMostOne("NewX outlined toString field for '$label' in $this", candidates)
}

private fun Method.newStringBuilderParameterOrder(): List<Int>? {
    if (!AccessFlags.STATIC.isSet(accessFlags)) return null
    val methodImpl = implementation ?: return null
    val instructions = methodImpl.instructions.toList()
    if (instructions.any { it is OffsetInstruction } || methodImpl.tryBlocks.isNotEmpty()) return null

    val parameterWidth =
        parameterTypes.sumOf { type ->
            val desc = type.toString()
            if (desc == "J" || desc == "D") 2 else 1
        }
    val parameterStart = methodImpl.registerCount - parameterWidth
    if (parameterStart < 0) return null

    val registerToSlot = mutableMapOf<Int, Int>()
    var currentReg = parameterStart
    parameterTypes.forEachIndexed { slot, type ->
        registerToSlot[currentReg] = slot
        val desc = type.toString()
        currentReg += if (desc == "J" || desc == "D") 2 else 1
    }

    val order = mutableListOf<Int>()
    for (index in instructions.indices) {
        val instruction = instructions[index]
        val reference = instruction.getReference<MethodReference>() ?: continue
        if (reference.definingClass != STRING_BUILDER_DESCRIPTOR) continue
        val isInitSeed = reference.name == "<init>" && reference.parameterTypes.size == 1
        val isAppend = reference.name == "append" && reference.parameterTypes.size == 1
        if (!isInitSeed && !isAppend) continue

        val used = instruction.registersUsed
        if (used.size < 2) return null
        val valueRegister = used[1]
        val sourceSlot =
            registerToSlot.entries
                .filter { (paramReg, _) ->
                    instructions.valueReaches(-1, paramReg, index, valueRegister)
                }.map { (_, slot) -> slot }
        if (sourceSlot.size != 1) return null
        order += sourceSlot[0]
    }
    return order.takeIf { it.isNotEmpty() }
}

private fun List<Instruction>.valueReaches(
    producerIndex: Int,
    sourceRegister: Int,
    consumerIndex: Int,
    targetRegister: Int,
): Boolean {
    if (producerIndex >= consumerIndex) return false
    val aliases = linkedSetOf(sourceRegister)
    for (index in (producerIndex + 1) until consumerIndex) {
        val instruction = this[index]
        if (instruction.opcode in OBJECT_MOVE_OPCODES || instruction.opcode in PRIMITIVE_MOVE_OPCODES) {
            val move = instruction as? TwoRegisterInstruction ?: return false
            if (move.registerB in aliases) {
                aliases += move.registerA
            } else {
                aliases -= move.registerA
            }
            continue
        }
        val written = instruction.destinationRegisterOrNull()
        if (written != null) {
            aliases -= written
        }
    }
    return targetRegister in aliases
}

private fun requireToStringMethod(
    classDef: ClassDef,
    label: String,
): Method =
    requireExactlyOne(
        "$label toString in ${classDef.type}",
        classDef.methods.filter { method ->
            method.name == "toString" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == STRING_DESCRIPTOR
        },
    )

private val FIELD_READ_OPCODES =
    setOf(
        Opcode.IGET,
        Opcode.IGET_WIDE,
        Opcode.IGET_OBJECT,
        Opcode.IGET_BOOLEAN,
        Opcode.IGET_BYTE,
        Opcode.IGET_CHAR,
        Opcode.IGET_SHORT,
    )

private val PRIMITIVE_MOVE_OPCODES =
    setOf(
        Opcode.MOVE,
        Opcode.MOVE_FROM16,
        Opcode.MOVE_16,
    )
