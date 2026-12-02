package app.crimera.patches.newx.timeline

import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.isObjectDescriptor
import app.crimera.patches.common.parameterDescriptors
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.crimera.patches.common.valueReachesRegister
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.TIMELINE_FILTER_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.opcode
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val BOTTOM_PAGING_SCOPE = "Lcom/x/urt/paging/bottom/"
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val BOOLEAN_DESCRIPTOR = "Z"
private const val BOOLEAN_OBJECT_DESCRIPTOR = "Ljava/lang/Boolean;"
private const val VOID_DESCRIPTOR = "V"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"
private const val ENUM_DESCRIPTOR = "Ljava/lang/Enum;"
private const val TRIPLE_DESCRIPTOR = "Lkotlin/Triple;"

private const val DUPLICATE_BOTTOM_CURSOR_LOG = "Duplicate bottom cursor request. Dropped."
private const val SUCCESS_TIMELINE_TYPE_LABEL = "Success(timelineType="
private const val BOOLEAN_VALUE_METHOD = "Ljava/lang/Boolean;->booleanValue()Z"
private const val COLLECTIONS_EMPTY_LIST_METHOD = "Ljava/util/Collections;->emptyList()$LIST_DESCRIPTOR"
private const val SHOULD_DISABLE_BOTTOM_PAGING_METHOD =
    "$TIMELINE_FILTER_DESCRIPTOR->shouldDisableBottomPaging($OBJECT_DESCRIPTOR)$BOOLEAN_DESCRIPTOR"

private const val BACKOFF_NONE_NAME = "None"
private const val BACKOFF_FAILURE_NAME = "FailureBackoff"
private const val BACKOFF_EMPTY_PAGE_NAME = "EmptyPageWait"
private const val TRIPLE_UNPACK_WINDOW = 24
private const val MAX_BYTE_REGISTER = 255

private object BottomPagingEventHandlerFingerprint : Fingerprint(
    definingClass = BOTTOM_PAGING_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(DUPLICATE_BOTTOM_CURSOR_LOG)),
    custom = { method, _ ->
        !AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.parameterTypes.size == 1 &&
            method.parameterDescriptors()[0].isObjectDescriptor()
    },
)

private object BottomPagingStateToStringFingerprint : Fingerprint(
    definingClass = BOTTOM_PAGING_SCOPE,
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string("BottomPagingState(canPage=")),
    custom = { method, _ ->
        methodContainsAllStrings(
            method,
            ", isLoading=",
            ", isBackingOff=",
            ", isTerminated=",
            ", cursorToUseForLoad=",
        )
    },
)

internal data class ResolvedBottomPagingRepositoryAccess(
    val repositoryField: FieldReference,
    val getTimelineTypeMethod: MethodReference,
    val isInterfaceCall: Boolean,
    val timelineTypeDescriptor: String,
)

internal data class ResolvedBottomPagingCollectorSite(
    val componentField: FieldReference,
    val insertionIndex: Int,
    val itemsRegister: Int,
    val terminatedRegister: Int,
    val backoffRegister: Int,
    val backoffNoneField: FieldReference,
)

@Suppress("unused")
val newXHidePostsForYouPatch =
    patch(
        name = "NewX: Hide Posts for you",
        description = "Hides the \"Posts for you\" section on the NewX Explore page and stops bottom pagination on that feed.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExploreTimelineModelAdapterPatch, newXTimelineFilterPatch)

        newXSettings {
            category(Categories.CONTENT) {
                toggle(
                    id = "newx.explore.hide_posts_for_you",
                    strings = settingStrings("piko_newx_hide_posts_for_you"),
                    order = 470,
                    defaultValue = true,
                )
            }
        }

        execute {
            val successMatch =
                requireExactlyOne(
                    "NewX timeline success constructor",
                    NewXTimelineSuccessFingerprint.scopedMatchAll(),
                )
            val timelineTypeDescriptor = resolveTimelineTypeDescriptor(successMatch.originalClassDef)

            val eventHandlerMatch =
                requireExactlyOne(
                    "NewX BottomPagingComponent event handler",
                    BottomPagingEventHandlerFingerprint.scopedMatchAll(),
                ) { match -> match.originalMethod.toString() }
            val componentClass = eventHandlerMatch.originalClassDef
            val repositoryAccess =
                resolveBottomPagingRepositoryAccess(
                    componentClass = componentClass,
                    timelineTypeDescriptor = timelineTypeDescriptor,
                    classByType = ::classDefByOrNull,
                )

            val stateMatch =
                requireExactlyOne(
                    "NewX BottomPagingState.toString()",
                    BottomPagingStateToStringFingerprint.scopedMatchAll(),
                ) { match -> match.originalClassDef.type }
            val stateCopyMethod = resolveBottomPagingStateCopyMethod(stateMatch.originalClassDef)

            val collectorMatch =
                requireExactlyOne(
                    "NewX BottomPagingComponent Triple collector invokeSuspend",
                    Fingerprint(
                        definingClass = BOTTOM_PAGING_SCOPE,
                        name = "invokeSuspend",
                        parameters = listOf(OBJECT_DESCRIPTOR),
                        returnType = OBJECT_DESCRIPTOR,
                        filters = listOf(opcode(Opcode.CHECK_CAST)),
                        custom = { method, classDef ->
                            !AccessFlags.STATIC.isSet(method.accessFlags) &&
                                classDef.instanceFields.any { field -> field.type == componentClass.type } &&
                                methodHasCheckCastTo(method, TRIPLE_DESCRIPTOR) &&
                                methodCalls(method, stateCopyMethod)
                        },
                    ).scopedMatchAll(),
                ) { match -> match.originalMethod.toString() }

            val collectorSite =
                resolveBottomPagingCollectorSite(
                    collectorClass = collectorMatch.originalClassDef,
                    invokeSuspendMethod = collectorMatch.originalMethod,
                    componentDescriptor = componentClass.type,
                    classByType = ::classDefByOrNull,
                )

            val eventHandlerMethod =
                eventHandlerMatch.classDef.ensureEntryScratchRegister(eventHandlerMatch.method)
            injectBottomPagingEventGuardHook(
                method = eventHandlerMethod,
                componentDescriptor = componentClass.type,
                repositoryAccess = repositoryAccess,
            )
            injectBottomPagingCollectorCutoffHook(
                method = collectorMatch.method,
                collectorDescriptor = collectorMatch.originalClassDef.type,
                collectorSite = collectorSite,
                repositoryAccess = repositoryAccess,
            )
        }
    }

internal fun resolveTimelineTypeDescriptor(successClass: ClassDef): String {
    val toStringMethod =
        requireExactlyOne(
            "NewX timeline Success.toString() in ${successClass.type}",
            successClass.methods.filter { method ->
                method.name == "toString" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == STRING_DESCRIPTOR
            },
        )
    return toStringMethod.fieldForToStringLabel(SUCCESS_TIMELINE_TYPE_LABEL).type
}

internal fun resolveBottomPagingRepositoryAccess(
    componentClass: ClassDef,
    timelineTypeDescriptor: String,
    classByType: (String) -> ClassDef?,
): ResolvedBottomPagingRepositoryAccess {
    val candidates = mutableListOf<ResolvedBottomPagingRepositoryAccess>()
    for (field in componentClass.instanceFields) {
        val repoClass = classByType(field.type) ?: continue
        val isInterface = AccessFlags.INTERFACE.isSet(repoClass.accessFlags)
        for (method in repoClass.methods) {
            if (AccessFlags.STATIC.isSet(method.accessFlags)) continue
            if (method.parameterTypes.isNotEmpty()) continue
            if (method.returnType != timelineTypeDescriptor) continue
            candidates +=
                ResolvedBottomPagingRepositoryAccess(
                    repositoryField = field,
                    getTimelineTypeMethod = method,
                    isInterfaceCall = isInterface,
                    timelineTypeDescriptor = timelineTypeDescriptor,
                )
        }
    }
    return requireExactlyOne(
        "NewX BottomPagingComponent repository timelineType getter in ${componentClass.type}",
        candidates.distinctBy { candidate ->
            "${candidate.repositoryField.name}:${candidate.repositoryField.type}|" +
                "${candidate.getTimelineTypeMethod.definingClass}->${candidate.getTimelineTypeMethod.name}"
        },
    ) { candidate ->
        "${candidate.repositoryField.name}:${candidate.repositoryField.type}->" +
            "${candidate.getTimelineTypeMethod.name}()"
    }
}

internal fun resolveBottomPagingStateCopyMethod(stateClass: ClassDef): MethodReference =
    requireExactlyOne(
        "NewX BottomPagingState copy helper in ${stateClass.type}",
        stateClass.methods.filter { method ->
            AccessFlags.STATIC.isSet(method.accessFlags) &&
                method.returnType == stateClass.type &&
                method.parameterTypes.isNotEmpty() &&
                method.parameterTypes[0].toString() == stateClass.type
        },
    )

internal fun resolveBottomPagingCollectorSite(
    collectorClass: ClassDef,
    invokeSuspendMethod: Method,
    componentDescriptor: String,
    classByType: (String) -> ClassDef?,
): ResolvedBottomPagingCollectorSite {
    val componentField =
        requireExactlyOne(
            "NewX BottomPagingComponent field in ${collectorClass.type}",
            collectorClass.instanceFields.filter { field -> field.type == componentDescriptor },
        ) { field -> "${field.name}:${field.type}" }

    val instructions =
        invokeSuspendMethod.implementation?.instructions?.toList()
            ?: throw PatchException("NewX BottomPagingComponent collector has no implementation: $invokeSuspendMethod")

    val tripleCastIndex =
        requireExactlyOne(
            "NewX BottomPagingComponent Triple check-cast in $invokeSuspendMethod",
            instructions.indices.filter { idx ->
                instructions[idx].opcode == Opcode.CHECK_CAST &&
                    instructions[idx].getReference<TypeReference>()?.type == TRIPLE_DESCRIPTOR
            },
        )
    val tripleRegister = (instructions[tripleCastIndex] as OneRegisterInstruction).registerA

    val windowStart = tripleCastIndex + 1
    var windowEnd = minOf(instructions.size, windowStart + TRIPLE_UNPACK_WINDOW)
    for (idx in windowStart until windowEnd) {
        val opcode = instructions[idx].opcode
        if (opcode == Opcode.RETURN ||
            opcode == Opcode.RETURN_OBJECT ||
            opcode == Opcode.RETURN_VOID ||
            opcode == Opcode.RETURN_WIDE ||
            opcode == Opcode.THROW
        ) {
            windowEnd = idx
            break
        }
    }

    val tripleReads =
        (windowStart until windowEnd).mapNotNull { idx ->
            val instruction = instructions[idx]
            if (instruction.opcode != Opcode.IGET_OBJECT) return@mapNotNull null
            val fieldRef = instruction.getReference<FieldReference>() ?: return@mapNotNull null
            if (fieldRef.definingClass != TRIPLE_DESCRIPTOR) return@mapNotNull null
            val twoReg = instruction as TwoRegisterInstruction
            if (!instructions.valueReachesRegister(tripleCastIndex, tripleRegister, idx, twoReg.registerB)) {
                return@mapNotNull null
            }
            TripleFieldRead(index = idx, fieldName = fieldRef.name, destinationRegister = twoReg.registerA)
        }

    data class UnpackedCandidate(
        val tripleFieldName: String,
        val endIndex: Int,
        val register: Int,
        val backoffNoneField: FieldReference? = null,
    )

    val itemsCandidates =
        (windowStart until windowEnd).mapNotNull { idx ->
            val instruction = instructions[idx]
            if (instruction.opcode != Opcode.CHECK_CAST) return@mapNotNull null
            if (instruction.getReference<TypeReference>()?.type != LIST_DESCRIPTOR) return@mapNotNull null
            val reg = (instruction as OneRegisterInstruction).registerA
            val sourceRead = findUniqueTripleSource(instructions, tripleReads, idx, reg) ?: return@mapNotNull null
            UnpackedCandidate(tripleFieldName = sourceRead.fieldName, endIndex = idx, register = reg)
        }
    val itemsCandidate =
        requireExactlyOne(
            "NewX BottomPagingComponent Triple items List cast in $invokeSuspendMethod",
            itemsCandidates,
        ) { candidate -> "idx=${candidate.endIndex}, reg=v${candidate.register}" }

    val terminatedCandidates =
        (windowStart until (windowEnd - 1)).mapNotNull { idx ->
            val instruction = instructions[idx]
            if (instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                return@mapNotNull null
            }
            val methodRef = instruction.getReference<MethodReference>() ?: return@mapNotNull null
            if (methodRef.toString() != BOOLEAN_VALUE_METHOD) return@mapNotNull null
            val moveResult = instructions[idx + 1]
            if (moveResult.opcode != Opcode.MOVE_RESULT) return@mapNotNull null
            val receiverReg = invokeFirstRegister(instruction) ?: return@mapNotNull null
            val boolCastIdx =
                (windowStart until idx).lastOrNull { castIdx ->
                    val cast = instructions[castIdx]
                    cast.opcode == Opcode.CHECK_CAST &&
                        cast.getReference<TypeReference>()?.type == BOOLEAN_OBJECT_DESCRIPTOR &&
                        instructions.valueReachesRegister(
                            castIdx,
                            (cast as OneRegisterInstruction).registerA,
                            idx,
                            receiverReg,
                        )
                } ?: return@mapNotNull null
            val boolCastReg = (instructions[boolCastIdx] as OneRegisterInstruction).registerA
            val sourceRead = findUniqueTripleSource(instructions, tripleReads, boolCastIdx, boolCastReg)
                ?: return@mapNotNull null
            UnpackedCandidate(
                tripleFieldName = sourceRead.fieldName,
                endIndex = idx + 1,
                register = (moveResult as OneRegisterInstruction).registerA,
            )
        }
    val terminatedCandidate =
        requireExactlyOne(
            "NewX BottomPagingComponent Triple hasBottomTerminated unbox in $invokeSuspendMethod",
            terminatedCandidates,
        ) { candidate -> "idx=${candidate.endIndex}, reg=v${candidate.register}" }

    val backoffCandidates =
        (windowStart until windowEnd).mapNotNull { idx ->
            val instruction = instructions[idx]
            if (instruction.opcode != Opcode.CHECK_CAST) return@mapNotNull null
            val typeDesc = instruction.getReference<TypeReference>()?.type ?: return@mapNotNull null
            val enumClass = classByType(typeDesc) ?: return@mapNotNull null
            val noneField = resolveBackoffNoneField(enumClass) ?: return@mapNotNull null
            val reg = (instruction as OneRegisterInstruction).registerA
            val sourceRead = findUniqueTripleSource(instructions, tripleReads, idx, reg) ?: return@mapNotNull null
            UnpackedCandidate(
                tripleFieldName = sourceRead.fieldName,
                endIndex = idx,
                register = reg,
                backoffNoneField = noneField,
            )
        }
    val backoffCandidate =
        requireExactlyOne(
            "NewX BottomPagingComponent Triple BackoffState cast in $invokeSuspendMethod",
            backoffCandidates,
        ) { candidate -> "idx=${candidate.endIndex}, reg=v${candidate.register}, field=${candidate.backoffNoneField}" }

    val distinctTripleFields =
        setOf(
            itemsCandidate.tripleFieldName,
            terminatedCandidate.tripleFieldName,
            backoffCandidate.tripleFieldName,
        )
    if (distinctTripleFields.size != 3) {
        throw PatchException(
            "NewX BottomPagingComponent Triple unpack components did not come from 3 distinct Triple fields: " +
                "$distinctTripleFields in $invokeSuspendMethod",
        )
    }

    val registers = listOf(itemsCandidate.register, terminatedCandidate.register, backoffCandidate.register)
    if (registers.distinct().size != 3) {
        throw PatchException(
            "NewX BottomPagingComponent Triple unpack registers collided: $registers in $invokeSuspendMethod",
        )
    }
    if (registers.any { reg -> reg !in 0..MAX_BYTE_REGISTER }) {
        throw PatchException(
            "NewX BottomPagingComponent Triple unpack registers exceed 8-bit DEX limit: $registers in $invokeSuspendMethod",
        )
    }

    val insertionIndex =
        maxOf(itemsCandidate.endIndex, terminatedCandidate.endIndex, backoffCandidate.endIndex) + 1
    if (insertionIndex >= instructions.size) {
        throw PatchException(
            "NewX BottomPagingComponent Triple unpack reached end of method at $insertionIndex in $invokeSuspendMethod",
        )
    }

    val branchTargets = collectBranchTargetIndices(instructions)
    val internalBranchTargets = branchTargets.filter { targetIdx -> targetIdx in windowStart until insertionIndex }
    if (internalBranchTargets.isNotEmpty()) {
        throw PatchException(
            "NewX BottomPagingComponent Triple unpack window has internal branch targets $internalBranchTargets " +
                "in $invokeSuspendMethod",
        )
    }

    return ResolvedBottomPagingCollectorSite(
        componentField = componentField,
        insertionIndex = insertionIndex,
        itemsRegister = itemsCandidate.register,
        terminatedRegister = terminatedCandidate.register,
        backoffRegister = backoffCandidate.register,
        backoffNoneField = backoffCandidate.backoffNoneField!!,
    )
}

/**
 * Guards `BottomPagingComponent.onEvent(PagingEvent)` at entry so `LoadMore` / `DEFERRED_RETRY`
 * events are dropped immediately on Explore (`EXPLORE_FOR_YOU`) when "Hide Posts for you" is enabled.
 */
internal fun injectBottomPagingEventGuardHook(
    method: MutableMethod,
    componentDescriptor: String,
    repositoryAccess: ResolvedBottomPagingRepositoryAccess,
) {
    if (AccessFlags.STATIC.isSet(method.accessFlags) || method.parameterTypes.size != 1) {
        throw PatchException("Unexpected NewX BottomPagingComponent event handler shape: $method")
    }
    val thisParamReg = method.p0Register
    val eventParamReg = thisParamReg + 1
    method.insertHook(
        index = 0,
        excludedRegisters = listOf(thisParamReg, eventParamReg),
        relocateBranchTargets = false,
    ) {
        val scratchReg = scratchRegister(RegisterLimit.FOUR_BIT)
        val selfReg =
            if (thisParamReg <= 15) {
                thisParamReg
            } else {
                move(scratchReg, thisParamReg, componentDescriptor)
                scratchReg
            }
        iget(scratchReg, selfReg, repositoryAccess.repositoryField)
        if (repositoryAccess.isInterfaceCall) {
            invokeInterface(repositoryAccess.getTimelineTypeMethod, scratchReg)
        } else {
            invokeVirtual(repositoryAccess.getTimelineTypeMethod, scratchReg)
        }
        moveResult(scratchReg, repositoryAccess.timelineTypeDescriptor)
        invokeStatic(methodReference(SHOULD_DISABLE_BOTTOM_PAGING_METHOD), scratchReg)
        moveResult(scratchReg, BOOLEAN_DESCRIPTOR)
        ifEqz(scratchReg, Target.Original)
        returnVoid()
    }
}

/**
 * Overrides the unpacked `(items, hasBottomTerminated, backoffState)` tuple in
 * `BottomPagingComponent`'s state-updating collector on Explore (`EXPLORE_FOR_YOU`) when
 * "Hide Posts for you" is enabled. Substituting `(emptyList(), false, BackoffState.None)` lets the
 * native collector publish `canPage=false, isBackingOff=false, isTerminated=false, cursorToUseForLoad=null`,
 * removing the bottom loading spinner and preventing `BottomPagingUi` from scheduling further loads.
 */
internal fun injectBottomPagingCollectorCutoffHook(
    method: MutableMethod,
    collectorDescriptor: String,
    collectorSite: ResolvedBottomPagingCollectorSite,
    repositoryAccess: ResolvedBottomPagingRepositoryAccess,
) {
    if (AccessFlags.STATIC.isSet(method.accessFlags)) {
        throw PatchException("Unexpected static NewX BottomPagingComponent collector: $method")
    }
    val thisParamReg = method.p0Register
    method.insertHook(
        index = collectorSite.insertionIndex,
        excludedRegisters =
            listOf(
                thisParamReg,
                collectorSite.itemsRegister,
                collectorSite.terminatedRegister,
                collectorSite.backoffRegister,
            ),
        relocateBranchTargets = true,
    ) {
        val scratchReg = scratchRegister(RegisterLimit.FOUR_BIT)
        val selfReg =
            if (thisParamReg <= 15) {
                thisParamReg
            } else {
                move(scratchReg, thisParamReg, collectorDescriptor)
                scratchReg
            }
        iget(scratchReg, selfReg, collectorSite.componentField)
        iget(scratchReg, scratchReg, repositoryAccess.repositoryField)
        if (repositoryAccess.isInterfaceCall) {
            invokeInterface(repositoryAccess.getTimelineTypeMethod, scratchReg)
        } else {
            invokeVirtual(repositoryAccess.getTimelineTypeMethod, scratchReg)
        }
        moveResult(scratchReg, repositoryAccess.timelineTypeDescriptor)
        invokeStatic(methodReference(SHOULD_DISABLE_BOTTOM_PAGING_METHOD), scratchReg)
        moveResult(scratchReg, BOOLEAN_DESCRIPTOR)
        ifEqz(scratchReg, Target.Original)
        invokeStatic(methodReference(COLLECTIONS_EMPTY_LIST_METHOD))
        moveResult(collectorSite.itemsRegister, LIST_DESCRIPTOR)
        constInt(collectorSite.terminatedRegister, 0)
        sget(collectorSite.backoffRegister, collectorSite.backoffNoneField)
    }
}

private data class TripleFieldRead(
    val index: Int,
    val fieldName: String,
    val destinationRegister: Int,
)

private fun findUniqueTripleSource(
    instructions: List<Instruction>,
    tripleReads: List<TripleFieldRead>,
    consumerIndex: Int,
    consumerRegister: Int,
): TripleFieldRead? {
    val matching =
        tripleReads.filter { read ->
            read.index < consumerIndex &&
                instructions.valueReachesRegister(read.index, read.destinationRegister, consumerIndex, consumerRegister)
        }
    return if (matching.size == 1) matching[0] else null
}

private fun resolveBackoffNoneField(enumClass: ClassDef): FieldReference? {
    if (!AccessFlags.ENUM.isSet(enumClass.accessFlags) && enumClass.superclass != ENUM_DESCRIPTOR) {
        return null
    }
    val enumFields = enumClass.staticFields.filter { field -> field.type == enumClass.type }
    val names = enumFields.map { field -> field.name }.toSet()
    if (BACKOFF_NONE_NAME !in names || BACKOFF_FAILURE_NAME !in names || BACKOFF_EMPTY_PAGE_NAME !in names) {
        return null
    }
    return requireExactlyOne(
        "NewX BackoffState.None static field in ${enumClass.type}",
        enumFields.filter { field -> field.name == BACKOFF_NONE_NAME },
    )
}

private fun invokeFirstRegister(instruction: Instruction): Int? =
    when (instruction) {
        is FiveRegisterInstruction -> instruction.registerC
        is RegisterRangeInstruction -> instruction.startRegister
        else -> null
    }

private fun collectBranchTargetIndices(instructions: List<Instruction>): Set<Int> {
    val offsetToIndex = HashMap<Int, Int>(instructions.size)
    var codeOffset = 0
    for (idx in instructions.indices) {
        offsetToIndex[codeOffset] = idx
        codeOffset += instructions[idx].codeUnits
    }
    val targets = HashSet<Int>()
    var currentOffset = 0
    for (instruction in instructions) {
        if (instruction is OffsetInstruction) {
            offsetToIndex[currentOffset + instruction.codeOffset]?.let(targets::add)
        }
        currentOffset += instruction.codeUnits
    }
    return targets
}

private fun MutableClass.ensureEntryScratchRegister(original: MutableMethod): MutableMethod {
    if (original.p0Register >= 1) return original
    val expanded = original.cloneMutable(additionalRegisters = 1)
    methods.remove(original)
    methods.add(expanded)
    return expanded
}

private fun methodContainsAllStrings(
    method: Method,
    vararg literals: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    val strings =
        instructions
            .mapNotNull { instruction ->
                if (instruction.opcode != Opcode.CONST_STRING && instruction.opcode != Opcode.CONST_STRING_JUMBO) {
                    null
                } else {
                    ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string
                }
            }.toSet()
    return literals.all { literal -> literal in strings }
}

private fun methodHasCheckCastTo(
    method: Method,
    typeDescriptor: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        instruction.opcode == Opcode.CHECK_CAST &&
            instruction.getReference<TypeReference>()?.type == typeDescriptor
    }
}

private fun methodCalls(
    method: Method,
    target: MethodReference,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    val expectedParams = target.parameterTypes.map(CharSequence::toString)
    return instructions.any { instruction ->
        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return@any false
        ref.definingClass == target.definingClass &&
            ref.name == target.name &&
            ref.returnType == target.returnType &&
            ref.parameterTypes.map(CharSequence::toString) == expectedParams
    }
}
