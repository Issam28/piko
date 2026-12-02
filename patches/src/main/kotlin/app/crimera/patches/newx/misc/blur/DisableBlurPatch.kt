/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.blur

import app.morphe.patcher.patch.classDefForEach
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.settings.SettingReadRegisterConstraint
import app.crimera.patches.settings.ToggleSettingDefinition
import app.crimera.patches.settings.injectRead
import app.crimera.patches.settings.injectReadWithDefault
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.common.requireExactlyOne
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.numberOfParameterRegisters
import app.morphe.patcher.util.numberOfParameterRegistersLogical
import app.morphe.patcher.util.p0Register
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val HAZE_SCOPE = "Ldev/chrisbanes/haze/"
private const val BOOLEAN_DESCRIPTOR = "Z"
private const val BOOLEAN_VALUE_OF_DESCRIPTOR = "Ljava/lang/Boolean;->valueOf(Z)Ljava/lang/Boolean;"
private const val COLLECTION_DESCRIPTOR = "Ljava/util/Collection;"
private const val RESOLVED_HAZE_BLUR_STYLE_MARKER = "ResolvedHazeBlurStyle(blurEnabled="
private const val OBJECT_INIT_DESCRIPTOR = "Ljava/lang/Object;-><init>()V"

private data class HazeBlurHookTarget(
    val method: MutableMethod,
    val insertionIndex: Int,
    val booleanRegister: Int,
    val excludedRegisters: List<Int>,
    val reservedSettingRegisterRange: IntRange? = null,
)

/**
 * 12.30 moved blur configuration off the Haze node property into the effect-scope recorder: the
 * scope lambda is invoked on a class that appends `(overrideKey, value)` entries to a list instead
 * of writing a node field. The boolean override is the only `(Z)V` method in the Haze scope that
 * boxes its parameter for an entry and appends the entry to the scope list, so this is the path
 * every `blurEnabled = ...` write takes.
 */
private fun Method.isHazeBlurEnabledRecorder(): Boolean {
    if (AccessFlags.STATIC.isSet(accessFlags) || !AccessFlags.PUBLIC.isSet(accessFlags)) return false
    if (returnType != "V" || parameterTypes.map(CharSequence::toString) != listOf(BOOLEAN_DESCRIPTOR)) {
        return false
    }

    val instructions = implementation?.instructions?.toList() ?: return false
    val inputRegister = p0Register + 1
    val boxCalls =
        instructions.filter { instruction ->
            instruction.opcode == Opcode.INVOKE_STATIC &&
                instruction.getReference<MethodReference>()?.toString() == BOOLEAN_VALUE_OF_DESCRIPTOR
        }
    if (boxCalls.size != 1) return false
    if ((boxCalls.single() as? Instruction35c)?.registerC != inputRegister) return false

    return instructions.any { instruction ->
        instruction.opcode == Opcode.INVOKE_INTERFACE &&
            instruction.getReference<MethodReference>()?.let { reference ->
                reference.definingClass == COLLECTION_DESCRIPTOR && reference.name == "add"
            } == true
    }
}

private fun ClassDef.isResolvedHazeBlurStyle(): Boolean =
    methods.any { method ->
        method.name == "toString" &&
            method.parameterTypes.isEmpty() &&
            method.returnType == "Ljava/lang/String;" &&
            method.implementation?.instructions?.any { instruction ->
                instruction.opcode == Opcode.CONST_STRING &&
                    instruction.getReference<StringReference>()?.string == RESOLVED_HAZE_BLUR_STYLE_MARKER
            } == true
    }

/**
 * Haze 2.x (X 12.48+) resolves every blur style lambda into an immutable `ResolvedHazeBlurStyle`
 * whose `blurEnabled` boolean governs whether `HazeBlurEffect` uses RenderEffect/RenderScript or
 * falls back to `ScrimBlurEffect` (preserving configured fallback tint and scrim effects).
 */
private fun resolveHaze2BlurStyleTarget(resolvedStyleClass: String): HazeBlurHookTarget {
    val styleClass = mutableClassDefBy(resolvedStyleClass)
    val blurEnabledField =
        requireExactlyOne(
            "NewX ResolvedHazeBlurStyle blurEnabled field in $resolvedStyleClass",
            styleClass.instanceFields.filter { field -> field.type == BOOLEAN_DESCRIPTOR },
        ) { it.toString() }
    val constructor =
        requireExactlyOne(
            "NewX ResolvedHazeBlurStyle constructor in $resolvedStyleClass",
            styleClass.methods.filter { method ->
                method.name == "<init>" &&
                    method.returnType == "V" &&
                    method.parameterTypes.map(CharSequence::toString).count { it == BOOLEAN_DESCRIPTOR } == 1
            },
        ) { it.toString() }
    val instructions =
        constructor.implementation?.instructions?.toList()
            ?: throw PatchException("NewX ResolvedHazeBlurStyle constructor has no implementation: $constructor")
    val superInitIndex =
        requireExactlyOne(
            "NewX ResolvedHazeBlurStyle Object.<init> call in $constructor",
            instructions.indices.filter { index ->
                instructions[index].opcode == Opcode.INVOKE_DIRECT &&
                    instructions[index].getReference<MethodReference>()?.toString() == OBJECT_INIT_DESCRIPTOR
            },
        )
    val writeIndex =
        requireExactlyOne(
            "NewX ResolvedHazeBlurStyle blurEnabled write in $constructor",
            instructions.indices.filter { index ->
                index > superInitIndex &&
                    instructions[index].opcode == Opcode.IPUT_BOOLEAN &&
                    instructions[index].getReference<FieldReference>()?.let { field ->
                        field.definingClass == resolvedStyleClass &&
                            field.name == blurEnabledField.name &&
                            field.type == BOOLEAN_DESCRIPTOR
                    } == true
            },
        )
    val writeInstruction =
        instructions[writeIndex] as? TwoRegisterInstruction
            ?: throw PatchException("NewX ResolvedHazeBlurStyle blurEnabled write is not 2-register: $constructor")
    val receiverRegister = constructor.p0Register
    val valueRegister = writeInstruction.registerA
    if (writeInstruction.registerB != receiverRegister) {
        throw PatchException(
            "NewX ResolvedHazeBlurStyle blurEnabled write receiver v${writeInstruction.registerB} " +
                "does not match p0 (v$receiverRegister) in $constructor",
        )
    }
    val originalRegisterCount =
        constructor.implementation?.registerCount
            ?: throw PatchException("NewX ResolvedHazeBlurStyle constructor has no register count: $constructor")
    val parameterRegisterCount = constructor.numberOfParameterRegisters
    val indexShift = constructor.numberOfParameterRegistersLogical
    val settingRegister = originalRegisterCount
    val expandedMethod =
        constructor.cloneMutable(
            additionalRegisters = parameterRegisterCount + 2,
        )
    val shiftedParameterStart = expandedMethod.p0Register
    if (settingRegister + 1 > 15 || settingRegister + 1 >= shiftedParameterStart) {
        throw PatchException(
            "NewX ResolvedHazeBlurStyle scratch registers v$settingRegister..v${settingRegister + 1} " +
                "are not free 4-bit locals below v$shiftedParameterStart in $constructor",
        )
    }
    styleClass.methods.remove(constructor)
    styleClass.methods.add(expandedMethod)
    val shiftedWriteIndex = writeIndex + indexShift
    val shiftedWrite =
        expandedMethod.instructions.getOrNull(shiftedWriteIndex) as? TwoRegisterInstruction
            ?: throw PatchException(
                "NewX ResolvedHazeBlurStyle shifted blurEnabled write missing at $shiftedWriteIndex in $expandedMethod",
            )
    if (shiftedWrite.opcode != Opcode.IPUT_BOOLEAN ||
        shiftedWrite.registerA != valueRegister ||
        shiftedWrite.registerB != receiverRegister
    ) {
        throw PatchException(
            "NewX ResolvedHazeBlurStyle shifted blurEnabled write changed at $shiftedWriteIndex in $expandedMethod",
        )
    }
    return HazeBlurHookTarget(
        method = expandedMethod,
        insertionIndex = shiftedWriteIndex,
        booleanRegister = valueRegister,
        excludedRegisters = listOf(receiverRegister, valueRegister),
        reservedSettingRegisterRange = settingRegister..settingRegister + 1,
    )
}

private fun resolveHazeBlurHookTarget(): HazeBlurHookTarget {
    val recorderClasses = mutableListOf<String>()
    val resolvedStyleClasses = mutableListOf<String>()
    classDefForEach { classDef ->
        if (!classDef.type.startsWith(HAZE_SCOPE)) return@classDefForEach
        if (classDef.methods.any { method -> method.implementation != null && method.isHazeBlurEnabledRecorder() }) {
            recorderClasses += classDef.type
        }
        if (classDef.isResolvedHazeBlurStyle()) {
            resolvedStyleClasses += classDef.type
        }
    }
    if (recorderClasses.isNotEmpty() && resolvedStyleClasses.isNotEmpty()) {
        throw PatchException(
            "Found both Haze 1.x recorder ($recorderClasses) and Haze 2.x ResolvedHazeBlurStyle ($resolvedStyleClasses)",
        )
    }
    if (resolvedStyleClasses.isNotEmpty()) {
        val styleClass =
            requireExactlyOne("NewX Haze 2.x ResolvedHazeBlurStyle class", resolvedStyleClasses) { it }
        return resolveHaze2BlurStyleTarget(styleClass)
    }
    val recorderClass =
        requireExactlyOne("NewX Haze blur override recorder class", recorderClasses) { it }
    val recorderMethods =
        mutableClassDefBy(recorderClass).methods.filter { method ->
            method.isHazeBlurEnabledRecorder()
        }
    val setter =
        requireExactlyOne("NewX Haze blur override recorder setter", recorderMethods) {
            it.toString()
        }
    val receiverRegister = setter.p0Register
    val inputRegister = receiverRegister + 1
    return HazeBlurHookTarget(
        method = setter,
        insertionIndex = 0,
        booleanRegister = inputRegister,
        excludedRegisters = listOf(receiverRegister, inputRegister),
    )
}

private fun patchHazeBlurTarget(
    target: HazeBlurHookTarget,
    disableBlur: ToggleSettingDefinition,
) {
    val method = target.method
    val inputRegister = target.booleanRegister
    if (inputRegister > 255) {
        throw PatchException(
            "NewX Haze blur setter input register exceeds bytecode limits: v$inputRegister",
        )
    }

    val read =
        target.reservedSettingRegisterRange?.let { registerRange ->
            disableBlur.injectReadWithDefault(
                method = method,
                index = target.insertionIndex,
                defaultValue = false,
                registerRange = registerRange,
            )
        } ?: disableBlur.injectRead(
            method = method,
            index = target.insertionIndex,
            excludedRegisters = target.excludedRegisters,
            registerConstraint = SettingReadRegisterConstraint.FOUR_BIT,
        )
    if (read.register in target.excludedRegisters) {
        throw PatchException(
            "NewX Haze blur setting register aliases an excluded register: v${read.register}",
        )
    }

    // The old external label was anchored on the original instruction at `target.insertionIndex`,
    // which is exactly the instruction the injected read left behind its own block, so
    // `Target.Original` addresses it. The plain insertion kept incoming labels on that
    // instruction, so the branch policy stays `false`.
    method.insertHook(
        index = read.nextIndex,
        relocateBranchTargets = false,
    ) {
        ifEqz(read.register, Target.Original)
        constInt(inputRegister, 0)
    }
}

@Suppress("unused")
val newXDisableBlurPatch =
    patch(
        name = "NewX: Disable blur effects",
        description =
            "Disables Haze blur in NewX Compose UI while preserving configured fallback tint and scrim effects.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val disableBlur =
            newXToggle(
                id = "newx.appearance.disable_blur",
                category = Categories.APPEARANCE,
                strings = settingStrings("piko_newx_disable_blur"),
                order = 100,
                defaultValue = false,
                rebootApp = true,
            )

        execute {
            val target = resolveHazeBlurHookTarget()
            patchHazeBlurTarget(target, disableBlur)
        }
    }
