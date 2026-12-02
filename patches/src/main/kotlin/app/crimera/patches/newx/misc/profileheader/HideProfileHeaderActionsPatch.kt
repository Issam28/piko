/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.profileheader

import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.patches.common.destinationRegisterOrNull
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAllOrNull
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.injectReadWithDefault
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.numberOfParameterRegisters
import app.morphe.patcher.util.numberOfParameterRegistersLogical
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.registersUsed
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val PROFILE_HEADER_SCOPE = "Lcom/x/profile/header/"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val OBJECT_INIT_DESCRIPTOR = "Ljava/lang/Object;-><init>()V"
private const val OBJECT_GET_CLASS_DESCRIPTOR = "Ljava/lang/Object;->getClass()Ljava/lang/Class;"
private const val INTRINSICS_CHECK_NOT_NULL_PARAM =
    "Lkotlin/jvm/internal/Intrinsics;->checkNotNullParameter(Ljava/lang/Object;Ljava/lang/String;)V"

private const val PROFILE_MENU_ITEMS_GROK_LABEL = "ProfileMenuItems(askGrokItem="
private const val PROFILE_MENU_ITEMS_SEARCH_LABEL = ", searchItem="
private const val PROFILE_MENU_ITEMS_OVERFLOW_LABEL = ", overflowItems="

private object ProfileMenuItemsFingerprint : Fingerprint(
    definingClass = PROFILE_HEADER_SCOPE,
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(
        string(PROFILE_MENU_ITEMS_GROK_LABEL),
        string(PROFILE_MENU_ITEMS_SEARCH_LABEL),
        string(PROFILE_MENU_ITEMS_OVERFLOW_LABEL),
    ),
)

internal data class ProfileMenuItemsClearTarget(
    val superInitIndex: Int,
    val grokWriteIndex: Int,
    val searchWriteIndex: Int,
    val grokValueRegister: Int,
    val searchValueRegister: Int,
    val receiverRegister: Int,
)

private fun isFieldWrite(instruction: Instruction, field: FieldReference): Boolean =
    instruction.opcode == Opcode.IPUT_OBJECT &&
        instruction.getReference<FieldReference>()?.let { reference ->
            reference.definingClass == field.definingClass &&
                reference.name == field.name &&
                reference.type == field.type
        } == true

private fun isNullCheckOnRegister(instruction: Instruction, register: Int): Boolean {
    val reference = instruction.getReference<MethodReference>()?.toString() ?: return false
    return when (reference) {
        OBJECT_GET_CLASS_DESCRIPTOR,
        INTRINSICS_CHECK_NOT_NULL_PARAM,
        -> instruction.registersUsed.firstOrNull() == register
        else -> false
    }
}

/**
 * Proves the primary `ProfileMenuItems` constructor writes nullable `askGrokItem` and `searchItem`
 * fields on `this` with distinct 4-bit registers and no null checks, so zeroing both registers
 * removes the Grok and search top-bar actions while leaving `overflowItems` (the 3-dot menu) intact.
 */
internal fun resolveProfileMenuItemsClearTarget(
    constructor: Method,
    askGrokField: FieldReference,
    searchField: FieldReference,
): ProfileMenuItemsClearTarget {
    if (constructor.name != "<init>" || AccessFlags.STATIC.isSet(constructor.accessFlags)) {
        throw PatchException("NewX ProfileMenuItems target is not an instance constructor: $constructor")
    }
    val implementation =
        constructor.implementation
            ?: throw PatchException("NewX ProfileMenuItems constructor has no implementation: $constructor")
    val instructions = implementation.instructions.toList()
    val paramRegisterCount =
        1 + constructor.parameterTypes.sumOf { type -> if (type.toString() == "J" || type.toString() == "D") 2 else 1 }
    val receiverRegister = implementation.registerCount - paramRegisterCount

    val superInitIndex =
        requireExactlyOne(
            "NewX ProfileMenuItems Object.<init> call in $constructor",
            instructions.indices.filter { index ->
                instructions[index].opcode == Opcode.INVOKE_DIRECT &&
                    instructions[index].getReference<MethodReference>()?.toString() == OBJECT_INIT_DESCRIPTOR
            },
        )

    val grokWriteIndex =
        requireExactlyOne(
            "NewX ProfileMenuItems askGrokItem write in $constructor",
            instructions.indices.filter { index ->
                index > superInitIndex && isFieldWrite(instructions[index], askGrokField)
            },
        )
    val searchWriteIndex =
        requireExactlyOne(
            "NewX ProfileMenuItems searchItem write in $constructor",
            instructions.indices.filter { index ->
                index > superInitIndex && isFieldWrite(instructions[index], searchField)
            },
        )

    val grokWrite =
        instructions[grokWriteIndex] as? TwoRegisterInstruction
            ?: throw PatchException("NewX ProfileMenuItems askGrokItem write is not 2-register: $constructor")
    val searchWrite =
        instructions[searchWriteIndex] as? TwoRegisterInstruction
            ?: throw PatchException("NewX ProfileMenuItems searchItem write is not 2-register: $constructor")

    if (grokWrite.registerB != receiverRegister || searchWrite.registerB != receiverRegister) {
        throw PatchException(
            "NewX ProfileMenuItems writes do not target p0 (v$receiverRegister) in $constructor",
        )
    }

    val grokReg = grokWrite.registerA
    val searchReg = searchWrite.registerA
    if (grokReg == searchReg) {
        throw PatchException(
            "NewX ProfileMenuItems askGrokItem and searchItem share register v$grokReg in $constructor",
        )
    }
    if (grokReg !in 0..15 || searchReg !in 0..15) {
        throw PatchException(
            "NewX ProfileMenuItems registers v$grokReg, v$searchReg exceed 4-bit const/4 range in $constructor",
        )
    }

    val nullChecked =
        instructions.any { instruction ->
            isNullCheckOnRegister(instruction, grokReg) || isNullCheckOnRegister(instruction, searchReg)
        }
    if (nullChecked) {
        throw PatchException(
            "NewX ProfileMenuItems constructor null-checks askGrokItem (v$grokReg) or searchItem (v$searchReg): $constructor",
        )
    }

    val firstIndex = minOf(grokWriteIndex, searchWriteIndex)
    val secondIndex = maxOf(grokWriteIndex, searchWriteIndex)
    val overwrittenBetween =
        instructions.subList(firstIndex, secondIndex).any { instruction ->
            instruction.destinationRegisterOrNull() in setOf(grokReg, searchReg)
        }
    if (overwrittenBetween) {
        throw PatchException(
            "NewX ProfileMenuItems overwrites askGrokItem or searchItem between writes in $constructor",
        )
    }

    return ProfileMenuItemsClearTarget(
        superInitIndex = superInitIndex,
        grokWriteIndex = grokWriteIndex,
        searchWriteIndex = searchWriteIndex,
        grokValueRegister = grokReg,
        searchValueRegister = searchReg,
        receiverRegister = receiverRegister,
    )
}

@Suppress("unused")
val newXHideProfileHeaderActionsPatch =
    patch(
        name = "NewX: Hide profile header actions",
        description =
            "Hides the Grok and search buttons in the top-right corner of NewX profile pages, " +
                "keeping only the overflow menu.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val hideProfileHeaderActions =
            newXToggle(
                id = "newx.profile.hide_header_actions",
                category = Categories.POST_ACTIONS_MEDIA,
                strings = settingStrings("piko_newx_hide_profile_header_actions"),
                order = 165,
                defaultValue = true,
            )

        execute {
            val menuItemsMatch =
                requireExactlyOne(
                    "NewX ProfileMenuItems model",
                    ProfileMenuItemsFingerprint.scopedMatchAllOrNull().orEmpty(),
                )
            val askGrokField = menuItemsMatch.fieldForToStringLabel(PROFILE_MENU_ITEMS_GROK_LABEL)
            val searchField = menuItemsMatch.fieldForToStringLabel(PROFILE_MENU_ITEMS_SEARCH_LABEL)
            val menuItemsClass = mutableClassDefBy(menuItemsMatch.originalClassDef.type)

            val constructor =
                requireExactlyOne(
                    "NewX ProfileMenuItems primary constructor in ${menuItemsClass.type}",
                    menuItemsClass.methods.filter { method ->
                        method.name == "<init>" &&
                            method.returnType == "V" &&
                            method.implementation?.instructions?.let { code ->
                                code.any { isFieldWrite(it, askGrokField) } &&
                                    code.any { isFieldWrite(it, searchField) }
                            } == true
                    },
                ) { it.toString() }

            val target = resolveProfileMenuItemsClearTarget(constructor, askGrokField, searchField)
            val originalRegisterCount =
                constructor.implementation?.registerCount
                    ?: throw PatchException("NewX ProfileMenuItems constructor has no register count: $constructor")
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
                    "NewX ProfileMenuItems scratch registers v$settingRegister..v${settingRegister + 1} " +
                        "are not free 4-bit locals below v$shiftedParameterStart in $constructor",
                )
            }
            menuItemsClass.methods.remove(constructor)
            menuItemsClass.methods.add(expandedMethod)

            val shiftedGrokIndex = target.grokWriteIndex + indexShift
            val shiftedSearchIndex = target.searchWriteIndex + indexShift
            val shiftedGrokWrite = expandedMethod.instructions.getOrNull(shiftedGrokIndex)
            val shiftedSearchWrite = expandedMethod.instructions.getOrNull(shiftedSearchIndex)
            if (shiftedGrokWrite == null ||
                !isFieldWrite(shiftedGrokWrite, askGrokField) ||
                (shiftedGrokWrite as? TwoRegisterInstruction)?.registerA != target.grokValueRegister ||
                shiftedSearchWrite == null ||
                !isFieldWrite(shiftedSearchWrite, searchField) ||
                (shiftedSearchWrite as? TwoRegisterInstruction)?.registerA != target.searchValueRegister
            ) {
                throw PatchException(
                    "NewX ProfileMenuItems shifted writes changed in $expandedMethod",
                )
            }

            // Clearing both nullable fields in ProfileMenuItems.<init> removes the Grok and search
            // buttons from both the expanded cover bar (ProfileCoverTrailingActions) and the
            // collapsed top bar while preserving overflowItems (the 3-dot menu).
            val insertionIndex = minOf(shiftedGrokIndex, shiftedSearchIndex)
            val read =
                hideProfileHeaderActions.injectReadWithDefault(
                    method = expandedMethod,
                    index = insertionIndex,
                    defaultValue = true,
                    registerRange = settingRegister..settingRegister + 1,
                )
            expandedMethod.insertHook(
                index = read.nextIndex,
                relocateBranchTargets = false,
            ) {
                ifEqz(read.register, Target.Original)
                constInt(target.grokValueRegister, 0)
                constInt(target.searchValueRegister, 0)
            }
        }
    }
