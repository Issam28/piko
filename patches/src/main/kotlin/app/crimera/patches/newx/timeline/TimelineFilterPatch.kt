package app.crimera.patches.newx.timeline

import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.models.newXTimelineModelAdapterPatch
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.TIMELINE_FILTER_DESCRIPTOR
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.p0Register
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method

private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val FILTER_TIMELINE_ITEMS_DESCRIPTOR =
    "$TIMELINE_FILTER_DESCRIPTOR->filterTimelineItems($OBJECT_DESCRIPTOR$OBJECT_DESCRIPTOR)$OBJECT_DESCRIPTOR"

internal data class ResolvedTimelineSuccessConstructorParameters(
    val timelineTypeOffset: Int,
    val timelineItemsOffset: Int,
)

internal fun resolveTimelineSuccessConstructorParameters(
    successClass: ClassDef,
    constructor: Method,
): ResolvedTimelineSuccessConstructorParameters {
    val toStringMethod =
        requireExactlyOne(
            "NewX timeline Success.toString() in ${successClass.type}",
            successClass.methods.filter { method ->
                method.name == "toString" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "Ljava/lang/String;"
            },
        )
    val timelineTypeField = toStringMethod.fieldForToStringLabel("Success(timelineType=")
    val timelineItemsField = toStringMethod.fieldForToStringLabel(", timelineItems=")
    val parameters = constructor.parameterTypes.map(CharSequence::toString)
    val timelineTypeIndex =
        requireExactlyOne(
            "NewX timeline Success constructor timelineType parameter (${timelineTypeField.type}) in $constructor",
            parameters.indices.filter { index -> parameters[index] == timelineTypeField.type },
        )
    val timelineItemsIndex =
        requireExactlyOne(
            "NewX timeline Success constructor timelineItems parameter (${timelineItemsField.type}) in $constructor",
            parameters.indices.filter { index -> parameters[index] == timelineItemsField.type },
        )
    if (timelineTypeIndex == timelineItemsIndex) {
        throw PatchException(
            "NewX timeline Success constructor timelineType and timelineItems share parameter index $timelineTypeIndex: $constructor",
        )
    }
    return ResolvedTimelineSuccessConstructorParameters(
        timelineTypeOffset = timelineTypeIndex + 1,
        timelineItemsOffset = timelineItemsIndex + 1,
    )
}

/** Installs the shared single-pass timeline filter hook used by individual features. */
internal val newXTimelineFilterPatch =
    patch(default = false) {
        compatibleWith(COMPATIBILITY_NEW_X)
        dependsOn(newXTimelineModelAdapterPatch)

        execute {
            val successConstructor =
                requireExactlyOne(
                    "NewX timeline success constructor",
                    NewXTimelineSuccessFingerprint.scopedMatchAll(),
                )
            val paramOffsets =
                resolveTimelineSuccessConstructorParameters(
                    successClass = successConstructor.originalClassDef,
                    constructor = successConstructor.originalMethod,
                )
            val method = successConstructor.method
            val timelineTypeRegister = method.p0Register + paramOffsets.timelineTypeOffset
            val itemsRegister = method.p0Register + paramOffsets.timelineItemsOffset
            method.insertHook(
                index = 0,
                // The old plain insertion left every incoming label on the constructor head, so a
                // branch that reached it keeps skipping the hook, exactly as before.
                relocateBranchTargets = false,
            ) {
                invokeStatic(
                    methodReference(FILTER_TIMELINE_ITEMS_DESCRIPTOR),
                    timelineTypeRegister,
                    itemsRegister,
                )
                moveResult(itemsRegister, OBJECT_DESCRIPTOR)
            }
        }
    }
