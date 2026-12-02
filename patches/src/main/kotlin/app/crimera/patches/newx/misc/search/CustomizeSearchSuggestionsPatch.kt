package app.crimera.patches.newx.misc.search

import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.OBJECT_MOVE_OPCODES
import app.crimera.patches.common.destinationRegisterOrNull
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.Groups
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SEARCH_SUGGESTIONS_FILTER_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.choice
import app.crimera.patches.settings.group
import app.crimera.patches.settings.multiChoice
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefByStrings
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.util.smali.toInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MethodImplementationBuilder
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val STRING_BUILDER_DESCRIPTOR = "Ljava/lang/StringBuilder;"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"
private const val BOOLEAN_DESCRIPTOR = "Z"

private const val SUGGESTION_TO_STRING_PREFIX = "Suggestion(text="
private const val SUGGESTION_DISPLAY_LABEL = ", displayString="
private const val USER_TO_STRING_PREFIX = "User(user="
private const val CASHTAG_TO_STRING_PREFIX = "Cashtag(cashtag="

private const val RECENT_SEARCH_USERS_LABEL = "RecentSearchData(users="
private const val RECENT_SEARCH_QUERIES_LABEL = ", queries="

private const val QUERY_STATE_PREFIX = "SearchQueryState(query="
private const val QUERY_STATE_TYPEAHEADS_LABEL = ", typeaheads="
private const val QUERY_STATE_RECENT_LABEL = ", recentSearchData="

private const val FILTER_TYPEAHEADS_METHOD =
    "$SEARCH_SUGGESTIONS_FILTER_DESCRIPTOR->filterTypeaheads($LIST_DESCRIPTOR)$LIST_DESCRIPTOR"
private const val FILTER_RECENT_SEARCHES_METHOD =
    "$SEARCH_SUGGESTIONS_FILTER_DESCRIPTOR->filterRecentSearches($OBJECT_DESCRIPTOR)$OBJECT_DESCRIPTOR"

private val SEARCH_SUGGESTION_OPTIONS =
    listOf(
        "User" to "piko_newx_search_suggestion_users",
        "Suggestion" to "piko_newx_search_suggestion_topics",
        "Cashtag" to "piko_newx_search_suggestion_cashtags",
        "RecentUsers" to "piko_newx_search_suggestion_recent_users",
        "RecentQueries" to "piko_newx_search_suggestion_recent_queries",
    )

internal data class ResolvedTypeaheadModels(
    val baseDescriptor: String,
    val userDescriptor: String,
    val suggestionDescriptor: String,
    val cashtagDescriptor: String,
)

internal data class ResolvedRecentSearchModel(
    val descriptor: String,
    val usersField: FieldReference,
    val queriesField: FieldReference,
    val constructor: MethodReference,
    val usersFirst: Boolean,
)

internal data class ResolvedSearchQueryStateTarget(
    val stateDescriptor: String,
    val constructor: Method,
    val insertionIndex: Int,
    val typeaheadsRegister: Int,
    val recentSearchRegister: Int,
)

private sealed interface FormatterArgument {
    data class Literal(val value: String) : FormatterArgument

    data class Field(val reference: FieldReference) : FormatterArgument
}

@Suppress("unused")
val customizeNewXSearchSuggestionsPatch =
    patch(
        name = "NewX: Customize search suggestions",
        description = "Lets you hide selected suggestion categories on the NewX search screen.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXSettings {
            category(Categories.CONTENT) {
                group(Groups.SEARCH) {
                    multiChoice(
                        id = "newx.search.hidden_suggestions",
                        strings = settingStrings("piko_newx_search_suggestions"),
                        order = 200,
                        defaultValue = emptySet(),
                        options =
                            SEARCH_SUGGESTION_OPTIONS.map { (id, titleResourceName) ->
                                choice(id, titleResourceName)
                            },
                    )
                }
            }
        }

        execute {
            val typeaheadModels =
                resolveTypeaheadModels(
                    suggestionCandidates = classDefByStrings(SUGGESTION_TO_STRING_PREFIX),
                    userCandidates = classDefByStrings(USER_TO_STRING_PREFIX),
                    cashtagCandidates = classDefByStrings(CASHTAG_TO_STRING_PREFIX),
                    classByType = ::classDefByOrNull,
                )
            val recentModel =
                resolveRecentSearchModel(
                    candidateClasses = classDefByStrings(RECENT_SEARCH_USERS_LABEL),
                    classByType = ::classDefByOrNull,
                )
            val stateTarget =
                resolveSearchQueryStateTarget(
                    candidateClasses = classDefByStrings(QUERY_STATE_PREFIX),
                    recentSearchDescriptor = recentModel.descriptor,
                )

            val mutableStateClass = mutableClassDefBy(stateTarget.stateDescriptor)
            val mutableConstructor =
                requireExactlyOne(
                    "NewX SearchQueryState primary constructor mutable method",
                    mutableStateClass.methods.filter { candidate ->
                        candidate.name == stateTarget.constructor.name &&
                            candidate.returnType == stateTarget.constructor.returnType &&
                            candidate.parameterTypes.map(CharSequence::toString) ==
                            stateTarget.constructor.parameterTypes.map(CharSequence::toString)
                    },
                )

            injectSearchQueryStateFilterHook(mutableConstructor, stateTarget, recentModel.descriptor)
            patchSearchSuggestionsBridges(typeaheadModels, recentModel)
        }
    }

internal fun resolveTypeaheadModels(
    suggestionCandidates: Iterable<ClassDef>,
    userCandidates: Iterable<ClassDef>,
    cashtagCandidates: Iterable<ClassDef>,
    classByType: (String) -> ClassDef?,
): ResolvedTypeaheadModels {
    val suggestionClass =
        requireExactlyOne(
            "NewX SearchTypeahead.Suggestion model",
            suggestionCandidates.filter { classDef ->
                val superclass = classDef.superclass
                superclass != null &&
                    superclass != OBJECT_DESCRIPTOR &&
                    classDef.methods.any { method ->
                        method.name == "toString" &&
                            method.parameterTypes.isEmpty() &&
                            methodContainsExactString(method, SUGGESTION_TO_STRING_PREFIX) &&
                            methodContainsExactString(method, SUGGESTION_DISPLAY_LABEL)
                    }
            },
        ) { classDef -> classDef.type }

    val baseDescriptor =
        suggestionClass.superclass
            ?: throw PatchException("NewX SearchTypeahead.Suggestion has no superclass: ${suggestionClass.type}")
    val baseClass =
        classByType(baseDescriptor)
            ?: throw PatchException("NewX SearchTypeahead base class was not found: $baseDescriptor")
    if (!AccessFlags.ABSTRACT.isSet(baseClass.accessFlags)) {
        throw PatchException("NewX SearchTypeahead base class is not abstract: $baseDescriptor")
    }

    val userClass =
        requireExactlyOne(
            "NewX SearchTypeahead.User model under $baseDescriptor",
            userCandidates.filter { classDef ->
                classDef.superclass == baseDescriptor &&
                    classDef.methods.any { method ->
                        method.name == "toString" &&
                            method.parameterTypes.isEmpty() &&
                            methodContainsExactString(method, USER_TO_STRING_PREFIX)
                    }
            },
        ) { classDef -> classDef.type }

    val cashtagClass =
        requireExactlyOne(
            "NewX SearchTypeahead.Cashtag model under $baseDescriptor",
            cashtagCandidates.filter { classDef ->
                classDef.superclass == baseDescriptor &&
                    classDef.methods.any { method ->
                        method.name == "toString" &&
                            method.parameterTypes.isEmpty() &&
                            methodContainsExactString(method, CASHTAG_TO_STRING_PREFIX)
                    }
            },
        ) { classDef -> classDef.type }

    val distinct = setOf(userClass.type, suggestionClass.type, cashtagClass.type)
    if (distinct.size != 3) {
        throw PatchException("NewX SearchTypeahead subclasses must be distinct: $distinct")
    }

    return ResolvedTypeaheadModels(
        baseDescriptor = baseDescriptor,
        userDescriptor = userClass.type,
        suggestionDescriptor = suggestionClass.type,
        cashtagDescriptor = cashtagClass.type,
    )
}

internal fun resolveRecentSearchModel(
    candidateClasses: Iterable<ClassDef>,
    classByType: (String) -> ClassDef?,
): ResolvedRecentSearchModel {
    val recentClass =
        requireExactlyOne(
            "NewX RecentSearchData model",
            candidateClasses.filter { classDef ->
                classDef.methods.any { method ->
                    method.name == "toString" &&
                        method.parameterTypes.isEmpty() &&
                        methodContainsExactString(method, RECENT_SEARCH_USERS_LABEL) &&
                        methodContainsExactString(method, RECENT_SEARCH_QUERIES_LABEL)
                }
            },
        ) { classDef -> classDef.type }

    val toStringMethod =
        requireExactlyOne(
            "NewX RecentSearchData toString in ${recentClass.type}",
            recentClass.methods.filter { method ->
                method.name == "toString" && method.parameterTypes.isEmpty()
            },
        )

    val (usersField, queriesField) =
        resolveRecentSearchFieldsFromToString(toStringMethod, recentClass.type, classByType)
    if (usersField.name == queriesField.name) {
        throw PatchException("NewX RecentSearchData users and queries resolved to the same field: $usersField")
    }
    listOf("users" to usersField, "queries" to queriesField).forEach { (label, fieldRef) ->
        val valid =
            fieldRef.definingClass == recentClass.type &&
                fieldRef.type == LIST_DESCRIPTOR &&
                recentClass.fields.any { field ->
                    field.name == fieldRef.name &&
                        field.type == LIST_DESCRIPTOR &&
                        AccessFlags.PUBLIC.isSet(field.accessFlags) &&
                        !AccessFlags.STATIC.isSet(field.accessFlags)
                }
        if (!valid) {
            throw PatchException(
                "NewX RecentSearchData $label field must be a public List field on ${recentClass.type}: $fieldRef",
            )
        }
    }

    val constructor =
        requireExactlyOne(
            "NewX RecentSearchData(List, List) constructor in ${recentClass.type}",
            recentClass.methods.filter { method ->
                method.name == "<init>" &&
                    !AccessFlags.SYNTHETIC.isSet(method.accessFlags) &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(LIST_DESCRIPTOR, LIST_DESCRIPTOR) &&
                    method.implementation != null
            },
        )
    val usersFirst = proveRecentConstructorParameterOrder(constructor, usersField, queriesField)

    return ResolvedRecentSearchModel(
        descriptor = recentClass.type,
        usersField = usersField,
        queriesField = queriesField,
        constructor = constructor,
        usersFirst = usersFirst,
    )
}

internal fun resolveSearchQueryStateTarget(
    candidateClasses: Iterable<ClassDef>,
    recentSearchDescriptor: String,
): ResolvedSearchQueryStateTarget {
    val stateClass =
        requireExactlyOne(
            "NewX SearchQueryState model",
            candidateClasses.filter { classDef ->
                classDef.methods.any { method ->
                    method.name == "toString" &&
                        method.parameterTypes.isEmpty() &&
                        methodContainsExactString(method, QUERY_STATE_PREFIX) &&
                        methodContainsExactString(method, QUERY_STATE_TYPEAHEADS_LABEL) &&
                        methodContainsExactString(method, QUERY_STATE_RECENT_LABEL)
                }
            },
        ) { classDef -> classDef.type }

    val toStringMethod =
        requireExactlyOne(
            "NewX SearchQueryState toString in ${stateClass.type}",
            stateClass.methods.filter { method ->
                method.name == "toString" && method.parameterTypes.isEmpty()
            },
        )

    val typeaheadsField =
        requireExactlyOne(
            "NewX SearchQueryState typeaheads List field in ${stateClass.type}",
            stateClass.fields.filter { field ->
                !AccessFlags.STATIC.isSet(field.accessFlags) && field.type == LIST_DESCRIPTOR
            },
        )
    val toStringInstructions =
        toStringMethod.implementation?.instructions?.toList()
            ?: throw PatchException("NewX SearchQueryState toString has no instructions: $toStringMethod")
    val readsTypeaheadsInToString =
        toStringInstructions.any { instruction ->
            instruction.opcode == Opcode.IGET_OBJECT &&
                instruction.getReference<FieldReference>()?.matchesField(typeaheadsField) == true
        }
    if (!readsTypeaheadsInToString) {
        throw PatchException(
            "NewX SearchQueryState List field $typeaheadsField is not read in toString: $toStringMethod",
        )
    }

    val recentSearchField = toStringMethod.fieldForToStringLabel(QUERY_STATE_RECENT_LABEL)
    if (recentSearchField.definingClass != stateClass.type || recentSearchField.type != recentSearchDescriptor) {
        throw PatchException(
            "NewX SearchQueryState recentSearchData field mismatch: expected $recentSearchDescriptor on " +
                "${stateClass.type}, found $recentSearchField",
        )
    }

    val primaryConstructor =
        requireExactlyOne(
            "NewX SearchQueryState primary constructor in ${stateClass.type}",
            stateClass.methods.filter { method ->
                method.name == "<init>" &&
                    !AccessFlags.SYNTHETIC.isSet(method.accessFlags) &&
                    method.implementation != null &&
                    methodWritesField(method, typeaheadsField) &&
                    methodWritesField(method, recentSearchField)
            },
        )

    val instructions = primaryConstructor.implementation!!.instructions.toList()
    val thisRegister = primaryConstructor.p0Register
    val superInitIndex =
        requireExactlyOne(
            "NewX SearchQueryState Object.<init> call in $primaryConstructor",
            instructions.indices.filter { index ->
                val instruction = instructions[index]
                val ref = instruction.getReference<MethodReference>() ?: return@filter false
                (instruction.opcode == Opcode.INVOKE_DIRECT || instruction.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                    ref.definingClass == OBJECT_DESCRIPTOR &&
                    ref.name == "<init>" &&
                    ref.parameterTypes.isEmpty() &&
                    instruction.registersUsed == listOf(thisRegister)
            },
        ) { index -> "@$index" }

    val typeaheadsPutIndex =
        requireExactlyOne(
            "NewX SearchQueryState typeaheads store in $primaryConstructor",
            instructions.indices.filter { index ->
                instructions[index].isInstanceFieldPut(thisRegister, typeaheadsField)
            },
        ) { index -> "@$index" }
    val recentPutIndex =
        requireExactlyOne(
            "NewX SearchQueryState recentSearchData store in $primaryConstructor",
            instructions.indices.filter { index ->
                instructions[index].isInstanceFieldPut(thisRegister, recentSearchField)
            },
        ) { index -> "@$index" }

    if (typeaheadsPutIndex <= superInitIndex || recentPutIndex <= superInitIndex) {
        throw PatchException(
            "NewX SearchQueryState field stores precede Object.<init> in $primaryConstructor",
        )
    }
    val insertionIndex = superInitIndex + 1
    val lastPutIndex = maxOf(typeaheadsPutIndex, recentPutIndex)
    if (instructions.subList(insertionIndex, lastPutIndex + 1).any { it is OffsetInstruction }) {
        throw PatchException(
            "NewX SearchQueryState constructor is not straight-line before field stores: $primaryConstructor",
        )
    }

    val typeaheadsRegister = (instructions[typeaheadsPutIndex] as TwoRegisterInstruction).registerA
    val recentSearchRegister = (instructions[recentPutIndex] as TwoRegisterInstruction).registerA
    if (typeaheadsRegister == recentSearchRegister) {
        throw PatchException(
            "NewX SearchQueryState typeaheads and recentSearchData share register v$typeaheadsRegister",
        )
    }
    if (typeaheadsRegister > 15 || recentSearchRegister > 15) {
        throw PatchException(
            "NewX SearchQueryState hook requires 4-bit registers, found v$typeaheadsRegister and " +
                "v$recentSearchRegister in $primaryConstructor",
        )
    }
    if (instructions.subList(insertionIndex, typeaheadsPutIndex).any { it.destinationRegisterOrNull() == typeaheadsRegister }) {
        throw PatchException(
            "NewX SearchQueryState typeaheads register v$typeaheadsRegister is written before store in $primaryConstructor",
        )
    }
    if (instructions.subList(insertionIndex, recentPutIndex).any { it.destinationRegisterOrNull() == recentSearchRegister }) {
        throw PatchException(
            "NewX SearchQueryState recentSearchData register v$recentSearchRegister is written before store in $primaryConstructor",
        )
    }

    return ResolvedSearchQueryStateTarget(
        stateDescriptor = stateClass.type,
        constructor = primaryConstructor,
        insertionIndex = insertionIndex,
        typeaheadsRegister = typeaheadsRegister,
        recentSearchRegister = recentSearchRegister,
    )
}

internal fun injectSearchQueryStateFilterHook(
    method: MutableMethod,
    target: ResolvedSearchQueryStateTarget,
    recentSearchDescriptor: String,
) = method.insertHook(
    index = target.insertionIndex,
    excludedRegisters = listOf(target.typeaheadsRegister, target.recentSearchRegister),
    relocateBranchTargets = false,
) {
    invokeStatic(methodReference(FILTER_TYPEAHEADS_METHOD), target.typeaheadsRegister)
    moveResult(target.typeaheadsRegister, LIST_DESCRIPTOR)
    invokeStatic(methodReference(FILTER_RECENT_SEARCHES_METHOD), target.recentSearchRegister)
    moveResult(target.recentSearchRegister, OBJECT_DESCRIPTOR)
    checkCast(target.recentSearchRegister, recentSearchDescriptor)
}

private fun patchSearchSuggestionsBridges(
    typeaheadModels: ResolvedTypeaheadModels,
    recentModel: ResolvedRecentSearchModel,
) {
    val extensionClass = mutableClassDefBy(SEARCH_SUGGESTIONS_FILTER_DESCRIPTOR)
    patchTypeaheadCheckBridge(extensionClass, "isUserTypeahead", typeaheadModels.userDescriptor)
    patchTypeaheadCheckBridge(extensionClass, "isSuggestionTypeahead", typeaheadModels.suggestionDescriptor)
    patchTypeaheadCheckBridge(extensionClass, "isCashtagTypeahead", typeaheadModels.cashtagDescriptor)
    patchRecentListGetterBridge(extensionClass, "getRecentUsers", recentModel.descriptor, recentModel.usersField)
    patchRecentListGetterBridge(extensionClass, "getRecentQueries", recentModel.descriptor, recentModel.queriesField)
    patchRecentFactoryBridge(extensionClass, recentModel)
}

private fun patchTypeaheadCheckBridge(
    extensionClass: MutableClass,
    bridgeName: String,
    targetDescriptor: String,
) {
    val bridge =
        requireExactlyOne(
            "NewX search typeahead check bridge $bridgeName in ${extensionClass.type}",
            extensionClass.methods.filter { method ->
                method.name == bridgeName &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(OBJECT_DESCRIPTOR) &&
                    method.returnType == BOOLEAN_DESCRIPTOR
            },
        )
    val register = bridge.p0Register
    if (register > 15) {
        throw PatchException("NewX search bridge $bridgeName requires a 4-bit register, found v$register")
    }
    bridge.insertHook(0, relocateBranchTargets = false) {
        instanceOf(register, register, targetDescriptor)
        returnValue(register)
    }
}

private fun patchRecentListGetterBridge(
    extensionClass: MutableClass,
    bridgeName: String,
    recentDescriptor: String,
    field: FieldReference,
) {
    val bridge =
        requireExactlyOne(
            "NewX recent search getter bridge $bridgeName in ${extensionClass.type}",
            extensionClass.methods.filter { method ->
                method.name == bridgeName &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(OBJECT_DESCRIPTOR) &&
                    method.returnType == LIST_DESCRIPTOR
            },
        )
    val register = bridge.p0Register
    if (register > 15) {
        throw PatchException("NewX search bridge $bridgeName requires a 4-bit register, found v$register")
    }
    bridge.insertHook(0, relocateBranchTargets = false) {
        checkCast(register, recentDescriptor)
        iget(register, register, field)
        returnObject(register)
    }
}

private fun patchRecentFactoryBridge(
    extensionClass: MutableClass,
    recentModel: ResolvedRecentSearchModel,
) {
    val placeholder =
        requireExactlyOne(
            "NewX recent search factory bridge in ${extensionClass.type}",
            extensionClass.methods.filter { method ->
                method.name == "createRecentSearchData" &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(LIST_DESCRIPTOR, LIST_DESCRIPTOR) &&
                    method.returnType == OBJECT_DESCRIPTOR
            },
        )

    val implementation =
        MethodImplementationBuilder(3).apply {
            addInstruction("return-void".toInstruction())
        }.methodImplementation
    val bridgeMethod =
        MutableMethod(
            ImmutableMethod(
                extensionClass.type,
                placeholder.name,
                listOf(
                    ImmutableMethodParameter(LIST_DESCRIPTOR, emptySet(), null),
                    ImmutableMethodParameter(LIST_DESCRIPTOR, emptySet(), null),
                ),
                OBJECT_DESCRIPTOR,
                placeholder.accessFlags,
                emptySet(),
                emptySet(),
                implementation,
            ),
        )
    val bridgeImpl =
        bridgeMethod.implementation
            ?: throw PatchException("NewX recent search factory bridge has no implementation")
    bridgeImpl.removeInstruction(bridgeImpl.instructions.lastIndex)

    // With registerCount = 3 on a static (List, List) method: v0 is local, v1 = p0 (users), v2 = p1 (queries).
    val firstArg = if (recentModel.usersFirst) 1 else 2
    val secondArg = if (recentModel.usersFirst) 2 else 1
    bridgeMethod.insertHook(0, relocateBranchTargets = false) {
        newInstance(0, recentModel.descriptor)
        invokeDirect(recentModel.constructor, 0, firstArg, secondArg)
        returnObject(0)
    }

    extensionClass.methods.remove(placeholder)
    extensionClass.methods.add(bridgeMethod)
}

private fun resolveRecentSearchFieldsFromToString(
    toStringMethod: Method,
    ownerDescriptor: String,
    classByType: (String) -> ClassDef?,
): Pair<FieldReference, FieldReference> {
    val instructions =
        toStringMethod.implementation?.instructions?.toList()
            ?: throw PatchException("NewX RecentSearchData toString has no instructions: $toStringMethod")

    val usesDirectStringBuilder =
        instructions.any { instruction ->
            val ref = instruction.getReference<MethodReference>() ?: return@any false
            ref.definingClass == STRING_BUILDER_DESCRIPTOR && ref.name == "append"
        }
    if (usesDirectStringBuilder) {
        return toStringMethod.fieldForToStringLabel(RECENT_SEARCH_USERS_LABEL) to
            toStringMethod.fieldForToStringLabel(RECENT_SEARCH_QUERIES_LABEL)
    }

    if (instructions.any { it is OffsetInstruction } || toStringMethod.implementation!!.tryBlocks.isNotEmpty()) {
        throw PatchException("NewX RecentSearchData outlined toString must be straight-line: $toStringMethod")
    }

    val formatterCallIndex =
        requireExactlyOne(
            "NewX RecentSearchData outlined toString formatter call in $toStringMethod",
            instructions.indices.filter { index ->
                val instruction = instructions[index]
                val ref = instruction.getReference<MethodReference>() ?: return@filter false
                (instruction.opcode == Opcode.INVOKE_STATIC || instruction.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                    ref.returnType == STRING_DESCRIPTOR &&
                    ref.parameterTypes.size >= 4
            },
        ) { index -> "@$index" }

    val callInstruction = instructions[formatterCallIndex]
    val formatterRef = callInstruction.getReference<MethodReference>()!!
    val callRegisters = callInstruction.registersUsed
    if (callRegisters.size != formatterRef.parameterTypes.size) {
        throw PatchException(
            "NewX RecentSearchData formatter call argument count mismatch in $toStringMethod: " +
                "${callRegisters.size} vs ${formatterRef.parameterTypes.size}",
        )
    }

    val thisRegister = toStringMethod.p0Register
    val resolvedArgs =
        callRegisters.mapIndexed { paramIndex, register ->
            paramIndex to resolveFormatterArgument(instructions, formatterCallIndex, register, thisRegister, ownerDescriptor)
        }.toMap()

    val formatterClass =
        classByType(formatterRef.definingClass)
            ?: throw PatchException("NewX RecentSearchData formatter owner not found: ${formatterRef.definingClass}")
    val formatterMethod =
        requireExactlyOne(
            "NewX RecentSearchData formatter method $formatterRef",
            formatterClass.methods.filter { method ->
                method.name == formatterRef.name &&
                    method.returnType == formatterRef.returnType &&
                    method.parameterTypes.map(CharSequence::toString) ==
                    formatterRef.parameterTypes.map(CharSequence::toString) &&
                    AccessFlags.STATIC.isSet(method.accessFlags)
            },
        )

    val appendParamOrder = resolveOutlinedStringBuilderParameterOrder(formatterMethod)
    val usersField = fieldFollowingLabelInOrder(appendParamOrder, resolvedArgs, RECENT_SEARCH_USERS_LABEL, toStringMethod)
    val queriesField =
        fieldFollowingLabelInOrder(appendParamOrder, resolvedArgs, RECENT_SEARCH_QUERIES_LABEL, toStringMethod)
    return usersField to queriesField
}

private fun resolveFormatterArgument(
    instructions: List<Instruction>,
    callIndex: Int,
    register: Int,
    thisRegister: Int,
    ownerDescriptor: String,
): FormatterArgument? {
    var tracked = register
    for (index in callIndex - 1 downTo 0) {
        val instruction = instructions[index]
        if (instruction.opcode in OBJECT_MOVE_OPCODES) {
            val move = instruction as? TwoRegisterInstruction ?: return null
            if (move.registerA == tracked) {
                tracked = move.registerB
            }
            continue
        }
        if (instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO) {
            if ((instruction as? OneRegisterInstruction)?.registerA == tracked) {
                val value = instruction.getReference<StringReference>()?.string ?: return null
                return FormatterArgument.Literal(value)
            }
            continue
        }
        if (instruction.opcode == Opcode.IGET_OBJECT) {
            val iget = instruction as? TwoRegisterInstruction ?: return null
            if (iget.registerA == tracked) {
                val field = instruction.getReference<FieldReference>() ?: return null
                val receiverIsThis =
                    traceParameterRegister(instructions, index, iget.registerB, setOf(thisRegister)) == thisRegister
                if (receiverIsThis && field.definingClass == ownerDescriptor) {
                    return FormatterArgument.Field(field)
                }
                return null
            }
            continue
        }
        if (instruction.destinationRegisterOrNull() == tracked) return null
    }
    return null
}

private fun resolveOutlinedStringBuilderParameterOrder(formatter: Method): List<Int> {
    val impl =
        formatter.implementation
            ?: throw PatchException("NewX outlined formatter has no implementation: $formatter")
    val instructions = impl.instructions.toList()
    if (instructions.any { it is OffsetInstruction } || impl.tryBlocks.isNotEmpty()) {
        throw PatchException("NewX outlined formatter must be straight-line: $formatter")
    }

    val paramRegisterToIndex = mutableMapOf<Int, Int>()
    var slot = formatter.p0Register
    formatter.parameterTypes.forEachIndexed { paramIndex, type ->
        paramRegisterToIndex[slot] = paramIndex
        slot += if (type.toString() == "J" || type.toString() == "D") 2 else 1
    }

    val builderNewIndex =
        requireExactlyOne(
            "NewX StringBuilder allocation in $formatter",
            instructions.indices.filter { index ->
                instructions[index].opcode == Opcode.NEW_INSTANCE &&
                    instructions[index].getReference<TypeReference>()?.type == STRING_BUILDER_DESCRIPTOR
            },
        ) { index -> "@$index" }
    val builderRegister = (instructions[builderNewIndex] as OneRegisterInstruction).registerA

    val appendedParams = mutableListOf<Int>()
    for (index in (builderNewIndex + 1) until instructions.size) {
        val instruction = instructions[index]
        val ref = instruction.getReference<MethodReference>() ?: continue
        if (ref.definingClass != STRING_BUILDER_DESCRIPTOR) continue
        if (ref.name != "<init>" && ref.name != "append") continue
        val used = instruction.registersUsed
        if (used.size != 2 || used[0] != builderRegister) continue
        val argReg = traceParameterRegister(instructions, index, used[1], paramRegisterToIndex.keys) ?: continue
        val paramIndex = paramRegisterToIndex[argReg] ?: continue
        appendedParams.add(paramIndex)
    }
    return appendedParams
}

private fun traceParameterRegister(
    instructions: List<Instruction>,
    callIndex: Int,
    register: Int,
    parameterRegisters: Set<Int>,
): Int? {
    var tracked = register
    for (index in callIndex - 1 downTo 0) {
        val instruction = instructions[index]
        if (instruction.opcode in OBJECT_MOVE_OPCODES) {
            val move = instruction as? TwoRegisterInstruction ?: return null
            if (move.registerA == tracked) {
                tracked = move.registerB
            }
            continue
        }
        if (instruction.destinationRegisterOrNull() == tracked) return null
    }
    return tracked.takeIf { it in parameterRegisters }
}

private fun fieldFollowingLabelInOrder(
    appendOrder: List<Int>,
    resolvedArgs: Map<Int, FormatterArgument?>,
    label: String,
    toStringMethod: Method,
): FieldReference {
    val labelPositions =
        appendOrder.indices.filter { position ->
            val arg = resolvedArgs[appendOrder[position]]
            arg is FormatterArgument.Literal && arg.value == label
        }
    val labelPos =
        requireExactlyOne("NewX outlined toString label '$label' in $toStringMethod", labelPositions) { pos ->
            "pos=$pos"
        }
    val nextParamIndex =
        appendOrder.getOrNull(labelPos + 1)
            ?: throw PatchException("NewX outlined toString label '$label' has no following value in $toStringMethod")
    val nextArg =
        resolvedArgs[nextParamIndex] as? FormatterArgument.Field
            ?: throw PatchException(
                "NewX outlined toString label '$label' is not followed by an instance field in $toStringMethod",
            )
    return nextArg.reference
}

private fun proveRecentConstructorParameterOrder(
    constructor: Method,
    usersField: FieldReference,
    queriesField: FieldReference,
): Boolean {
    val instructions =
        constructor.implementation?.instructions?.toList()
            ?: throw PatchException("NewX RecentSearchData constructor has no instructions: $constructor")
    val thisRegister = constructor.p0Register
    val param0Register = thisRegister + 1
    val param1Register = thisRegister + 2

    val usersPutIndex =
        requireExactlyOne(
            "NewX RecentSearchData users store in $constructor",
            instructions.indices.filter { index ->
                instructions[index].isInstanceFieldPut(thisRegister, usersField)
            },
        ) { index -> "@$index" }
    val queriesPutIndex =
        requireExactlyOne(
            "NewX RecentSearchData queries store in $constructor",
            instructions.indices.filter { index ->
                instructions[index].isInstanceFieldPut(thisRegister, queriesField)
            },
        ) { index -> "@$index" }

    val usersSource =
        traceParameterRegister(
            instructions,
            usersPutIndex,
            (instructions[usersPutIndex] as TwoRegisterInstruction).registerA,
            setOf(param0Register, param1Register),
        )
    val queriesSource =
        traceParameterRegister(
            instructions,
            queriesPutIndex,
            (instructions[queriesPutIndex] as TwoRegisterInstruction).registerA,
            setOf(param0Register, param1Register),
        )

    return when {
        usersSource == param0Register && queriesSource == param1Register -> true
        usersSource == param1Register && queriesSource == param0Register -> false
        else ->
            throw PatchException(
                "NewX RecentSearchData constructor parameter mapping is ambiguous in $constructor: " +
                    "users=$usersSource, queries=$queriesSource",
            )
    }
}

private fun methodWritesField(
    method: Method,
    field: FieldReference,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        instruction.opcode == Opcode.IPUT_OBJECT &&
            instruction.getReference<FieldReference>()?.matchesField(field) == true
    }
}

private fun Instruction.isInstanceFieldPut(
    receiverRegister: Int,
    field: FieldReference,
): Boolean {
    if (opcode != Opcode.IPUT_OBJECT) return false
    val put = this as? TwoRegisterInstruction ?: return false
    if (put.registerB != receiverRegister) return false
    return getReference<FieldReference>()?.matchesField(field) == true
}

private fun FieldReference.matchesField(other: FieldReference): Boolean =
    definingClass == other.definingClass && name == other.name && type == other.type

private fun methodContainsExactString(
    method: Method,
    literal: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        (instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO) &&
            ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string == literal
    }
}
