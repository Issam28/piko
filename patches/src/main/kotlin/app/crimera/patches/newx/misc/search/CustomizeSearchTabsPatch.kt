package app.crimera.patches.newx.misc.search

import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.Groups
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SEARCH_TAB_FILTER_DESCRIPTOR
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
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val OBJECT_ARRAY_DESCRIPTOR = "[Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"
private const val ITERATOR_DESCRIPTOR = "Ljava/util/Iterator;"
private const val ENUM_DESCRIPTOR = "Ljava/lang/Enum;"
private const val ENUM_NAME_DESCRIPTOR = "$ENUM_DESCRIPTOR->name()$STRING_DESCRIPTOR"

private const val SEARCH_TAB_TO_STRING_PREFIX = "SearchTab(searchType="
private const val SEARCH_TAB_TITLE_LABEL = ", titleResId="
private const val SEARCH_PAGES_KEY_PREFIX = "SearchPages_"
private const val SEARCH_TYPE_NAME_BRIDGE = "getSearchTypeName"
private const val SEARCH_TAB_FILTER_METHOD =
    "$SEARCH_TAB_FILTER_DESCRIPTOR->filterToArray($LIST_DESCRIPTOR)$OBJECT_ARRAY_DESCRIPTOR"

private const val ITERATOR_LOOKAHEAD_WINDOW = 20

private val SEARCH_TAB_OPTIONS =
    listOf(
        "Top" to "piko_newx_search_tab_top",
        "Latest" to "piko_newx_search_tab_latest",
        "People" to "piko_newx_search_tab_people",
        "Media" to "piko_newx_search_tab_media",
        "Lists" to "piko_newx_search_tab_lists",
    )

internal data class ResolvedSearchTabModel(
    val searchTabDescriptor: String,
    val searchTypeDescriptor: String,
    val searchTypeField: FieldReference,
)

internal data class ResolvedSearchTabsFactory(
    val factory: MethodReference,
    val tabsField: FieldReference,
)

internal data class ResolvedSearchTabsHookSite(
    val iteratorIndex: Int,
    val tabsRegister: Int,
)

@Suppress("unused")
val customizeNewXSearchTabsPatch =
    patch(
        name = "NewX: Customize search tab items",
        description = "Lets you hide selected tabs on the NewX search results screen.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXSettings {
            category(Categories.CONTENT) {
                group(Groups.SEARCH) {
                    multiChoice(
                        id = "newx.search.hidden_tabs",
                        strings = settingStrings("piko_newx_search_tabs"),
                        order = 100,
                        defaultValue = emptySet(),
                        options =
                            SEARCH_TAB_OPTIONS.map { (id, titleResourceName) ->
                                choice(id, titleResourceName)
                            },
                    )
                }
            }
        }

        execute {
            val tabModel =
                resolveSearchTabModel(
                    candidateClasses = classDefByStrings(SEARCH_TAB_TO_STRING_PREFIX),
                    classByType = ::classDefByOrNull,
                )
            val pagesBuilder =
                resolveSearchPagesBuilderMethod(
                    candidateClasses = classDefByStrings(SEARCH_PAGES_KEY_PREFIX),
                    searchTypeDescriptor = tabModel.searchTypeDescriptor,
                )
            val componentClass =
                classDefByOrNull(pagesBuilder.definingClass)
                    ?: throw PatchException(
                        "NewX search result component class is not in the APK: ${pagesBuilder.definingClass}",
                    )
            val tabsFactory = resolveSearchTabsFactory(componentClass, tabModel.searchTabDescriptor)
            val hookSite =
                resolveSearchTabsHookSite(
                    method = pagesBuilder,
                    searchTabDescriptor = tabModel.searchTabDescriptor,
                    searchTypeField = tabModel.searchTypeField,
                    tabsField = tabsFactory.tabsField,
                )

            val mutableComponentClass = mutableClassDefBy(pagesBuilder.definingClass)
            val mutablePagesBuilder =
                requireExactlyOne(
                    "NewX search result pages builder mutable method",
                    mutableComponentClass.methods.filter { candidate ->
                        candidate.name == pagesBuilder.name &&
                            candidate.returnType == pagesBuilder.returnType &&
                            candidate.parameterTypes.map(CharSequence::toString) ==
                            pagesBuilder.parameterTypes.map(CharSequence::toString)
                    },
                )

            injectSearchTabsFilterHook(mutablePagesBuilder, hookSite, tabsFactory.factory)
            patchSearchTypeNameBridge(tabModel)
        }
    }

internal fun resolveSearchTabModel(
    candidateClasses: Iterable<ClassDef>,
    classByType: (String) -> ClassDef?,
): ResolvedSearchTabModel {
    val tabClass =
        requireExactlyOne(
            "NewX SearchTab model",
            candidateClasses.filter { classDef ->
                classDef.methods.any { method ->
                    method.name == "toString" &&
                        method.parameterTypes.isEmpty() &&
                        methodContainsExactString(method, SEARCH_TAB_TO_STRING_PREFIX) &&
                        methodContainsExactString(method, SEARCH_TAB_TITLE_LABEL)
                }
            },
        ) { classDef -> classDef.type }

    val toStringMethod =
        requireExactlyOne(
            "NewX SearchTab toString in ${tabClass.type}",
            tabClass.methods.filter { method ->
                method.name == "toString" && method.parameterTypes.isEmpty()
            },
        )
    val searchTypeField = toStringMethod.fieldForToStringLabel(SEARCH_TAB_TO_STRING_PREFIX)
    if (searchTypeField.definingClass != tabClass.type ||
        tabClass.fields.none { field ->
            field.name == searchTypeField.name &&
                field.type == searchTypeField.type &&
                AccessFlags.PUBLIC.isSet(field.accessFlags) &&
                !AccessFlags.STATIC.isSet(field.accessFlags)
        }
    ) {
        throw PatchException(
            "NewX SearchTab searchType field must be a public instance field on ${tabClass.type}: $searchTypeField",
        )
    }

    val searchTypeClass =
        classByType(searchTypeField.type)
            ?: throw PatchException("NewX SearchType enum class was not found: ${searchTypeField.type}")
    if (searchTypeClass.superclass != ENUM_DESCRIPTOR) {
        throw PatchException("NewX SearchType is not an Enum: ${searchTypeClass.type}")
    }
    val declaredEnumConstants =
        searchTypeClass.fields
            .filter { field ->
                AccessFlags.STATIC.isSet(field.accessFlags) && field.type == searchTypeClass.type
            }.map { field -> field.name }
            .toSet()
    val missingConstants = SEARCH_TAB_OPTIONS.map { (id, _) -> id }.filter { id -> id !in declaredEnumConstants }
    if (missingConstants.isNotEmpty()) {
        throw PatchException(
            "NewX SearchType enum ${searchTypeClass.type} is missing expected constants: $missingConstants",
        )
    }

    return ResolvedSearchTabModel(
        searchTabDescriptor = tabClass.type,
        searchTypeDescriptor = searchTypeClass.type,
        searchTypeField = searchTypeField,
    )
}

internal fun resolveSearchPagesBuilderMethod(
    candidateClasses: Iterable<ClassDef>,
    searchTypeDescriptor: String,
): Method {
    val candidates =
        candidateClasses.flatMap { classDef ->
            classDef.methods.filter { method ->
                method.implementation != null &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(searchTypeDescriptor) &&
                    methodContainsExactString(method, SEARCH_PAGES_KEY_PREFIX)
            }
        }
    return requireExactlyOne("NewX search result pages builder", candidates)
}

internal fun resolveSearchTabsFactory(
    componentClass: ClassDef,
    searchTabDescriptor: String,
): ResolvedSearchTabsFactory {
    val expectedArrayDescriptor = "[$searchTabDescriptor"
    val candidates =
        componentClass.methods
            .filter { method -> method.name == "<init>" && method.implementation != null }
            .flatMap { constructor ->
                val instructions = constructor.implementation!!.instructions.toList()
                instructions.indices.mapNotNull { index ->
                    val arrayInstruction = instructions[index]
                    if (arrayInstruction.opcode != Opcode.FILLED_NEW_ARRAY &&
                        arrayInstruction.opcode != Opcode.FILLED_NEW_ARRAY_RANGE
                    ) {
                        return@mapNotNull null
                    }
                    if (arrayInstruction.getReference<TypeReference>()?.type != expectedArrayDescriptor) {
                        return@mapNotNull null
                    }
                    val arrayResult = instructions.getOrNull(index + 1) ?: return@mapNotNull null
                    if (arrayResult.opcode != Opcode.MOVE_RESULT_OBJECT) return@mapNotNull null
                    val arrayRegister = (arrayResult as? OneRegisterInstruction)?.registerA ?: return@mapNotNull null

                    val factoryInvoke = instructions.getOrNull(index + 2) ?: return@mapNotNull null
                    if (factoryInvoke.opcode != Opcode.INVOKE_STATIC &&
                        factoryInvoke.opcode != Opcode.INVOKE_STATIC_RANGE
                    ) {
                        return@mapNotNull null
                    }
                    val factoryRef = factoryInvoke.getReference<MethodReference>() ?: return@mapNotNull null
                    if (factoryRef.parameterTypes.map(CharSequence::toString) != listOf(OBJECT_ARRAY_DESCRIPTOR)) {
                        return@mapNotNull null
                    }
                    if (factoryInvoke.registersUsed != listOf(arrayRegister)) return@mapNotNull null
                    if (!factoryRef.returnType.startsWith("L") ||
                        !factoryRef.returnType.endsWith(';') ||
                        factoryRef.returnType == OBJECT_DESCRIPTOR
                    ) {
                        return@mapNotNull null
                    }

                    val factoryResult = instructions.getOrNull(index + 3) ?: return@mapNotNull null
                    if (factoryResult.opcode != Opcode.MOVE_RESULT_OBJECT) return@mapNotNull null
                    val listRegister = (factoryResult as? OneRegisterInstruction)?.registerA ?: return@mapNotNull null

                    val store = instructions.getOrNull(index + 4) ?: return@mapNotNull null
                    if (store.opcode != Opcode.IPUT_OBJECT) return@mapNotNull null
                    val put = store as? TwoRegisterInstruction ?: return@mapNotNull null
                    if (put.registerA != listRegister) return@mapNotNull null
                    val fieldRef = store.getReference<FieldReference>() ?: return@mapNotNull null
                    if (fieldRef.definingClass != componentClass.type || fieldRef.type != factoryRef.returnType) {
                        return@mapNotNull null
                    }

                    ResolvedSearchTabsFactory(factory = factoryRef, tabsField = fieldRef)
                }
            }
    return requireExactlyOne(
        "NewX search tabs persistent list factory in ${componentClass.type}",
        candidates,
    ) { candidate -> "${candidate.factory} -> ${candidate.tabsField}" }
}

internal fun resolveSearchTabsHookSite(
    method: Method,
    searchTabDescriptor: String,
    searchTypeField: FieldReference,
    tabsField: FieldReference,
): ResolvedSearchTabsHookSite {
    val instructions =
        method.implementation?.instructions?.toList()
            ?: throw PatchException("NewX search result pages builder has no instructions: $method")

    val candidates =
        instructions.indices.mapNotNull { index ->
            val instruction = instructions[index]
            if (instruction.opcode != Opcode.INVOKE_INTERFACE &&
                instruction.opcode != Opcode.INVOKE_INTERFACE_RANGE
            ) {
                return@mapNotNull null
            }
            val reference = instruction.getReference<MethodReference>() ?: return@mapNotNull null
            if (reference.definingClass != LIST_DESCRIPTOR ||
                reference.name != "iterator" ||
                reference.parameterTypes.isNotEmpty() ||
                reference.returnType != ITERATOR_DESCRIPTOR
            ) {
                return@mapNotNull null
            }
            val tabsRegister =
                requireExactlyOne(
                    "NewX search tabs iterator receiver in $method @ $index",
                    instruction.registersUsed,
                ) { register -> "v$register" }

            val loadsTabsFieldIntoRegister =
                instructions.subList(0, index).any { preceding ->
                    preceding.opcode == Opcode.IGET_OBJECT &&
                        (preceding as? TwoRegisterInstruction)?.registerA == tabsRegister &&
                        preceding.getReference<FieldReference>()?.let { field ->
                            field.definingClass == tabsField.definingClass &&
                                field.name == tabsField.name &&
                                field.type == tabsField.type
                        } == true
                }
            if (!loadsTabsFieldIntoRegister) return@mapNotNull null

            val lookaheadEnd = minOf(instructions.size, index + ITERATOR_LOOKAHEAD_WINDOW)
            val lookahead = instructions.subList(index + 1, lookaheadEnd)
            val castsToSearchTab =
                lookahead.any { next ->
                    next.opcode == Opcode.CHECK_CAST &&
                        next.getReference<TypeReference>()?.type == searchTabDescriptor
                }
            val readsSearchTypeField =
                lookahead.any { next ->
                    next.opcode == Opcode.IGET_OBJECT &&
                        next.getReference<FieldReference>()?.let { field ->
                            field.definingClass == searchTypeField.definingClass &&
                                field.name == searchTypeField.name &&
                                field.type == searchTypeField.type
                        } == true
                }
            if (!castsToSearchTab || !readsSearchTypeField) return@mapNotNull null

            ResolvedSearchTabsHookSite(iteratorIndex = index, tabsRegister = tabsRegister)
        }

    val hookSite =
        requireExactlyOne("NewX search tabs iterator hook site in $method", candidates) { candidate ->
            "@${candidate.iteratorIndex} v${candidate.tabsRegister}"
        }
    if (hookSite.tabsRegister > 15) {
        throw PatchException(
            "NewX search tabs hook requires a 4-bit register, found v${hookSite.tabsRegister} in $method",
        )
    }
    return hookSite
}

/**
 * Filters the search tabs list right before the initial-tab search loop and rebuilds NewX's
 * persistent list via the resolved factory.
 *
 * The iterator call is the merge point of both the filtered and unfiltered tab paths, so
 * `relocateBranchTargets = true` routes every incoming path through the filter while reusing the
 * existing 4-bit list register.
 */
internal fun injectSearchTabsFilterHook(
    method: MutableMethod,
    hookSite: ResolvedSearchTabsHookSite,
    factory: MethodReference,
) = method.insertHook(
    index = hookSite.iteratorIndex,
    excludedRegisters = listOf(hookSite.tabsRegister),
    relocateBranchTargets = true,
) {
    invokeStatic(methodReference(SEARCH_TAB_FILTER_METHOD), hookSite.tabsRegister)
    moveResult(hookSite.tabsRegister, OBJECT_ARRAY_DESCRIPTOR)
    invokeStatic(factory, hookSite.tabsRegister)
    moveResult(hookSite.tabsRegister, factory.returnType)
}

private fun patchSearchTypeNameBridge(model: ResolvedSearchTabModel) {
    val extensionClass = mutableClassDefBy(SEARCH_TAB_FILTER_DESCRIPTOR)
    val bridge =
        requireExactlyOne(
            "NewX search tab type name bridge in $SEARCH_TAB_FILTER_DESCRIPTOR",
            extensionClass.methods.filter { method ->
                method.name == SEARCH_TYPE_NAME_BRIDGE &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(OBJECT_DESCRIPTOR) &&
                    method.returnType == STRING_DESCRIPTOR
            },
        )
    val register = bridge.p0Register
    if (register > 15) {
        throw PatchException(
            "NewX search tab type name bridge requires a 4-bit parameter register, found v$register in $bridge",
        )
    }

    bridge.insertHook(0, relocateBranchTargets = false) {
        checkCast(register, model.searchTabDescriptor)
        iget(register, register, model.searchTypeField)
        invokeVirtual(methodReference(ENUM_NAME_DESCRIPTOR), register)
        moveResult(register, STRING_DESCRIPTOR)
        returnObject(register)
    }
}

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
