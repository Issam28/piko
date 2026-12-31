/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.search

import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.parameterDescriptors
import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.crimera.patches.common.scopedMatchAllOrNull
import app.crimera.patches.common.valueReachesRegister
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.Groups
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SETTINGS_REGISTRY_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.group
import app.crimera.patches.settings.returnVoidIfEnabled
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.opcode
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefByStrings
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val X_PACKAGE_SCOPE = "Lcom/x/"
private const val EXPLORE_SCOPE = "Lcom/x/explore/"
private const val NAVIGATION_SCOPE = "Lcom/x/navigation/"
private const val UI_COMMON_SCOPE = "Lcom/x/ui/common/"
private const val TEXTFIELD_SCOPE = "Lcom/x/ui/common/textfield/"
private const val SEARCH_FILTER_SCOPE = "Lcom/x/search/result/filter/"

private const val TEXT_INPUT_PACKAGE_PREFIX = "Landroidx/compose/foundation/text/input/"
private const val COMPOSER_DESCRIPTOR = "Landroidx/compose/runtime/Composer;"
private const val MODIFIER_DESCRIPTOR = "Landroidx/compose/ui/Modifier;"
private const val FUNCTION_ZERO_DESCRIPTOR = "Lkotlin/jvm/functions/Function0;"
private const val FUNCTION_ONE_DESCRIPTOR = "Lkotlin/jvm/functions/Function1;"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val BOOLEAN_DESCRIPTOR = "Z"
private const val INTEGER_DESCRIPTOR = "I"
private const val VOID_DESCRIPTOR = "V"

private const val SEARCH_ICON_LABEL = "Search"
private const val OPEN_SEARCH_QUERY_LABEL = "OpenSearchQuery"

private const val SEARCH_QUERY_ARGS_PREFIX = "SearchQueryArgs(initialQuery="
private const val SEARCH_QUERY_ARGS_TYPE_LABEL = ", searchType="
private const val COMMUNITIES_SEARCH_ARGS_PREFIX = "CommunitiesSearchArgs(initialQuery="
private const val SPACES_SEARCH_ARGS_PREFIX = "SpacesSearchArgs(initialQuery="
private const val DM_INBOX_SEARCH_ARGS_LABEL = "DmInboxSearchNavigationArgs"

private const val CHECK_SETTING_LABEL = "check_hide_search_bar"
private const val MINIMUM_ENTRY_SCRATCH_REGISTERS = 2

private const val SETTINGS_GET_BOOLEAN_METHOD =
    "$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault($STRING_DESCRIPTOR)$BOOLEAN_DESCRIPTOR"

internal data class ResolvedSearchBarMethods(
    val ownerDescriptor: String,
    val clickableSearchBar: Method,
    val editableSearchBar: Method,
)

internal data class ResolvedBlockedSearchRoutes(
    val searchQueryArgsDescriptor: String,
    val blockedDescriptors: List<String>,
)

private object SharedSearchIconLambdaFingerprint : Fingerprint(
    definingClass = TEXTFIELD_SCOPE,
    filters = listOf(string(SEARCH_ICON_LABEL)),
    custom = { _, classDef ->
        isDirectPackageMember(classDef.type, TEXTFIELD_SCOPE)
    },
)

// 12.49 moved the icon lambda into a merged class and replaced the literal "Search" with a
// string resource; 12.54 merged the shared search bar owner into a sibling com.x.ui.common.* class.
private object SharedEditableSearchBarOwnerFingerprint : Fingerprint(
    definingClass = UI_COMMON_SCOPE,
    returnType = VOID_DESCRIPTOR,
    custom = { method, _ ->
        isEditableSharedSearchBar(method)
    },
)

private object FilteredSearchBarOwnerFingerprint : Fingerprint(
    definingClass = X_PACKAGE_SCOPE,
    returnType = VOID_DESCRIPTOR,
    custom = { method, _ ->
        isEditableFilteredSearchBar(method) || isClickableFilteredSearchBar(method)
    },
)

@Suppress("unused")
val newXHideSearchBarPatch =
    patch(
        name = "NewX: Hide search bar",
        description = "Removes the search bar on Explore and across NewX, and blocks opening the search screen.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val hideSearchBar =
            newXSettings {
                category(Categories.CONTENT) {
                    group(Groups.SEARCH) {
                        toggle(
                            id = "newx.search.hide_search_bar",
                            strings = settingStrings("piko_newx_hide_search_bar"),
                            order = 300,
                            defaultValue = true,
                        )
                    }
                }
            }

        execute {
            // 1. Hide the shared NewX search bar composables (clickable pill used on Explore,
            // side column, Search results, DMs, etc., and editable search field used on Search
            // query, drawer, DMs, lists, share sheet, etc.).
            val sharedOwnerCandidates =
                SharedEditableSearchBarOwnerFingerprint
                    .scopedMatchAll()
                    .map { it.originalClassDef }
                    .distinctBy { it.type }
            val (sharedOwnerDescriptor, sharedSearchBarMethods) =
                resolveSharedSearchBarMethodsBySignature(sharedOwnerCandidates)
            val mutableSharedOwner = mutableClassDefBy(sharedOwnerDescriptor)
            sharedSearchBarMethods.forEach { method ->
                hideSearchBar.returnVoidIfEnabled(
                    mutableSharedOwner.requireMutableMethod(method, "NewX shared search bar"),
                    0,
                )
            }

            // 2. Hide the separate filtered search bar composables used on Search Results and
            // Search Query in builds that ship them (12.57+ unified them into the shared search bar).
            val filteredOwnerCandidates =
                FilteredSearchBarOwnerFingerprint
                    .scopedMatchAllOrNull()
                    .orEmpty()
                    .map { it.originalClassDef }
                    .distinctBy { it.type }
            if (filteredOwnerCandidates.isNotEmpty()) {
                resolveFilteredSearchBarTargets(filteredOwnerCandidates)
                    .groupBy({ it.first }, { it.second })
                    .forEach { (ownerDescriptor, methods) ->
                        val mutableFilteredOwner = mutableClassDefBy(ownerDescriptor)
                        methods.forEach { method ->
                            hideSearchBar.returnVoidIfEnabled(
                                mutableFilteredOwner.requireMutableMethod(
                                    method,
                                    "NewX filtered search bar",
                                ),
                                0,
                            )
                        }
                    }
            }

            // 3. Block navigation to search-entry screens across every concrete Navigator
            // implementation so re-tapping or long-pressing the Explore bottom tab (or tapping
            // secondary search buttons) cannot open Search.
            val blockedRoutes =
                resolveBlockedSearchRouteTypes(
                    searchQueryCandidates = classDefByStrings(SEARCH_QUERY_ARGS_PREFIX),
                    communitiesSearchCandidates = classDefByStrings(COMMUNITIES_SEARCH_ARGS_PREFIX),
                    spacesSearchCandidates = classDefByStrings(SPACES_SEARCH_ARGS_PREFIX),
                    dmInboxSearchCandidates = classDefByStrings(DM_INBOX_SEARCH_ARGS_LABEL),
                )
            val openSearchEventType =
                resolveExploreOpenSearchEventType(classDefByStrings(OPEN_SEARCH_QUERY_LABEL))

            val exploreHandlerMethods =
                Fingerprint(
                    definingClass = EXPLORE_SCOPE,
                    returnType = VOID_DESCRIPTOR,
                    filters = listOf(opcode(Opcode.NEW_INSTANCE), opcode(Opcode.INVOKE_INTERFACE)),
                    custom = { method, classDef ->
                        isDirectPackageMember(classDef.type, EXPLORE_SCOPE) &&
                            methodReferencesType(method, openSearchEventType) &&
                            methodInstantiatesType(method, blockedRoutes.searchQueryArgsDescriptor)
                    },
                ).scopedMatchAll()
                    .map { it.originalMethod }
            val navigatorPush =
                resolveNavigatorPushMethod(
                    exploreMethods = exploreHandlerMethods,
                    openSearchEventType = openSearchEventType,
                    searchQueryArgsType = blockedRoutes.searchQueryArgsDescriptor,
                )
            val navigatorArgsDescriptor = navigatorPush.parameterTypes[0].toString()

            val navigatorCandidateClasses =
                Fingerprint(
                    definingClass = X_PACKAGE_SCOPE,
                    returnType = VOID_DESCRIPTOR,
                    parameters = listOf(navigatorArgsDescriptor, BOOLEAN_DESCRIPTOR),
                    custom = { method, classDef ->
                        method.name == navigatorPush.name &&
                            method.implementation != null &&
                            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
                            !AccessFlags.STATIC.isSet(method.accessFlags) &&
                            !AccessFlags.INTERFACE.isSet(classDef.accessFlags) &&
                            classImplementsInterface(classDef, navigatorPush.definingClass, ::classDefByOrNull)
                    },
                ).scopedMatchAllOrNull()
                    .orEmpty()
                    .map { it.originalClassDef }
                    .distinctBy { it.type }

            val navigatorImplementations =
                resolveNavigatorPushImplementations(
                    candidateClasses = navigatorCandidateClasses,
                    navigatorPush = navigatorPush,
                    classByType = ::classDefByOrNull,
                )

            navigatorImplementations.forEach { implementationMethod ->
                val mutableOwner = mutableClassDefBy(implementationMethod.definingClass)
                val mutablePush =
                    mutableOwner.requireMutableMethod(
                        implementationMethod,
                        "NewX Navigator.push implementation",
                    )
                val targetPush = mutableOwner.ensureEntryScratchRegisters(mutablePush, MINIMUM_ENTRY_SCRATCH_REGISTERS)
                injectBlockSearchRoutesHook(
                    method = targetPush,
                    settingId = hideSearchBar.id,
                    argsDescriptor = navigatorArgsDescriptor,
                    blockedRouteDescriptors = blockedRoutes.blockedDescriptors,
                )
            }
        }
    }

internal fun resolveSharedSearchIconLambda(candidateClasses: Iterable<ClassDef>): ClassDef =
    requireExactlyOne(
        "NewX shared search icon lambda in $TEXTFIELD_SCOPE",
        candidateClasses
            .distinctBy { it.type }
            .filter { classDef ->
                isDirectPackageMember(classDef.type, TEXTFIELD_SCOPE) &&
                    classDef.methods.any { method -> methodContainsExactString(method, SEARCH_ICON_LABEL) }
            },
    ) { classDef -> classDef.type }

internal fun resolveSharedSearchBarMethods(
    searchIconClass: ClassDef,
    candidateOwnerClasses: Iterable<ClassDef>,
): ResolvedSearchBarMethods {
    val ownerClass =
        requireExactlyOne(
            "NewX shared search bar owner class in $TEXTFIELD_SCOPE",
            candidateOwnerClasses
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, TEXTFIELD_SCOPE) &&
                        classDef.methods.any { method ->
                            method.name == "<clinit>" && methodInstantiatesType(method, searchIconClass.type)
                        }
                },
        ) { classDef -> classDef.type }

    return resolveSharedSearchBarMethodsFromOwner(ownerClass)
}

internal fun resolveSharedSearchBarMethodsBySignature(
    candidateOwnerClasses: Iterable<ClassDef>,
): Pair<String, List<Method>> {
    val ownerClass =
        requireExactlyOne(
            "NewX shared search bar owner class in $UI_COMMON_SCOPE",
            candidateOwnerClasses
                .distinctBy { it.type }
                .filter { classDef ->
                    classDef.type.startsWith(UI_COMMON_SCOPE) &&
                        classDef.methods.any(::isEditableSharedSearchBar) &&
                        classDef.methods.any(::isClickableSharedSearchBar)
                },
        ) { classDef -> classDef.type }
    val clickable = ownerClass.methods.filter(::isClickableSharedSearchBar)
    val editable = ownerClass.methods.filter(::isEditableSharedSearchBar)
    if (clickable.isEmpty() || editable.isEmpty()) {
        throw PatchException(
            "Expected clickable and editable shared search bars in ${ownerClass.type}, " +
                "found clickable=${clickable.size}, editable=${editable.size}",
        )
    }
    return ownerClass.type to (clickable + editable)
}

private fun resolveSharedSearchBarMethodsFromOwner(ownerClass: ClassDef): ResolvedSearchBarMethods {
    val clickableSearchBar =
        requireExactlyOne(
            "NewX clickable search bar composable in ${ownerClass.type}",
            ownerClass.methods.filter(::isClickableSharedSearchBar),
        )
    val editableSearchBar =
        requireExactlyOne(
            "NewX editable search bar composable in ${ownerClass.type}",
            ownerClass.methods.filter(::isEditableSharedSearchBar),
        )
    if (sameSignature(clickableSearchBar, editableSearchBar)) {
        throw PatchException("NewX clickable and editable search bars resolved to the same method: $clickableSearchBar")
    }
    return ResolvedSearchBarMethods(
        ownerDescriptor = ownerClass.type,
        clickableSearchBar = clickableSearchBar,
        editableSearchBar = editableSearchBar,
    )
}

internal fun resolveFilteredSearchBarTargets(
    candidateClasses: Iterable<ClassDef>,
): List<Pair<String, Method>> {
    val scopedClasses =
        candidateClasses
            .distinctBy { it.type }
            .filter { classDef -> classDef.type.startsWith(X_PACKAGE_SCOPE) }
    val editableMatches =
        scopedClasses.flatMap { classDef ->
            classDef.methods.filter(::isEditableFilteredSearchBar).map { method -> classDef.type to method }
        }
    val clickableMatches =
        scopedClasses.flatMap { classDef ->
            classDef.methods.filter(::isClickableFilteredSearchBar).map { method -> classDef.type to method }
        }
    if (editableMatches.size != 1 || clickableMatches.size !in 1..2) {
        throw PatchException(
            "Expected clickable and editable filtered search bars in $X_PACKAGE_SCOPE, " +
                "found clickable=${clickableMatches.size}, editable=${editableMatches.size}",
        )
    }
    return clickableMatches + editableMatches
}

internal fun resolveFilteredSearchBarMethods(candidateClasses: Iterable<ClassDef>): ResolvedSearchBarMethods {
    val editableMatches =
        candidateClasses
            .distinctBy { it.type }
            .filter { classDef -> isDirectPackageMember(classDef.type, SEARCH_FILTER_SCOPE) }
            .flatMap { classDef ->
                classDef.methods
                    .filter(::isEditableFilteredSearchBar)
                    .map { method -> classDef to method }
            }
    val (ownerClass, editableSearchBar) =
        requireExactlyOne("NewX editable filtered search bar composable", editableMatches) { (_, method) ->
            method.toString()
        }

    val clickableSearchBar =
        requireExactlyOne(
            "NewX clickable filtered search bar composable in ${ownerClass.type}",
            ownerClass.methods.filter(::isClickableFilteredSearchBar),
        )
    if (sameSignature(clickableSearchBar, editableSearchBar)) {
        throw PatchException(
            "NewX filtered clickable and editable search bars resolved to the same method: $clickableSearchBar",
        )
    }
    return ResolvedSearchBarMethods(
        ownerDescriptor = ownerClass.type,
        clickableSearchBar = clickableSearchBar,
        editableSearchBar = editableSearchBar,
    )
}

internal fun resolveBlockedSearchRouteTypes(
    searchQueryCandidates: Iterable<ClassDef>,
    communitiesSearchCandidates: Iterable<ClassDef>,
    spacesSearchCandidates: Iterable<ClassDef>,
    dmInboxSearchCandidates: Iterable<ClassDef>,
): ResolvedBlockedSearchRoutes {
    val searchQueryArgs =
        requireExactlyOne(
            "NewX SearchQueryArgs navigation model",
            searchQueryCandidates
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, NAVIGATION_SCOPE) &&
                        hasToStringWithExactLiterals(classDef, SEARCH_QUERY_ARGS_PREFIX, SEARCH_QUERY_ARGS_TYPE_LABEL)
                },
        ) { classDef -> classDef.type }

    val communitiesSearchArgs =
        requireAtMostOne(
            "NewX CommunitiesSearchArgs navigation model",
            communitiesSearchCandidates
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, NAVIGATION_SCOPE) &&
                        hasToStringWithExactLiterals(classDef, COMMUNITIES_SEARCH_ARGS_PREFIX)
                },
        ) { classDef -> classDef.type }

    val spacesSearchArgs =
        requireAtMostOne(
            "NewX SpacesSearchArgs navigation model",
            spacesSearchCandidates
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, NAVIGATION_SCOPE) &&
                        hasToStringWithExactLiterals(classDef, SPACES_SEARCH_ARGS_PREFIX)
                },
        ) { classDef -> classDef.type }

    val dmInboxSearchArgs =
        requireAtMostOne(
            "NewX DmInboxSearchNavigationArgs navigation model",
            dmInboxSearchCandidates
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, NAVIGATION_SCOPE) &&
                        hasToStringWithExactLiterals(classDef, DM_INBOX_SEARCH_ARGS_LABEL)
                },
        ) { classDef -> classDef.type }

    val blockedDescriptors =
        listOfNotNull(
            searchQueryArgs.type,
            communitiesSearchArgs?.type,
            spacesSearchArgs?.type,
            dmInboxSearchArgs?.type,
        ).distinct()

    return ResolvedBlockedSearchRoutes(
        searchQueryArgsDescriptor = searchQueryArgs.type,
        blockedDescriptors = blockedDescriptors,
    )
}

internal fun resolveExploreOpenSearchEventType(candidateClasses: Iterable<ClassDef>): String =
    requireExactlyOne(
        "NewX Explore OpenSearchQuery event class",
        candidateClasses
            .distinctBy { it.type }
            .filter { classDef ->
                isDirectPackageMember(classDef.type, EXPLORE_SCOPE) &&
                    hasToStringWithExactLiterals(classDef, OPEN_SEARCH_QUERY_LABEL)
            },
    ) { classDef -> classDef.type }.type

internal fun resolveNavigatorPushMethod(
    exploreMethods: Iterable<Method>,
    openSearchEventType: String,
    searchQueryArgsType: String,
): MethodReference {
    val eventHandler =
        requireExactlyOne(
            "NewX Explore OpenSearchQuery event handler",
            exploreMethods.filter { method ->
                method.implementation != null &&
                    method.returnType == VOID_DESCRIPTOR &&
                    methodReferencesType(method, openSearchEventType) &&
                    methodInstantiatesType(method, searchQueryArgsType)
            },
        )

    val instructions =
        eventHandler.implementation?.instructions?.toList()
            ?: throw PatchException("NewX Explore event handler has no instructions: $eventHandler")

    val pushCandidates = mutableListOf<MethodReference>()
    for (newIndex in instructions.indices) {
        val newInstruction = instructions[newIndex]
        if (newInstruction.opcode != Opcode.NEW_INSTANCE) continue
        if (newInstruction.getReference<TypeReference>()?.type != searchQueryArgsType) continue
        val argsReg = (newInstruction as? OneRegisterInstruction)?.registerA ?: continue

        for (callIndex in (newIndex + 1) until instructions.size) {
            val call = instructions[callIndex]
            if (call.opcode != Opcode.INVOKE_INTERFACE && call.opcode != Opcode.INVOKE_INTERFACE_RANGE) {
                continue
            }
            val methodRef = call.getReference<MethodReference>() ?: continue
            if (!methodRef.definingClass.startsWith(NAVIGATION_SCOPE)) continue
            if (methodRef.returnType != VOID_DESCRIPTOR) continue
            val params = methodRef.parameterTypes.map(CharSequence::toString)
            if (params.size != 2 || !params[0].startsWith(NAVIGATION_SCOPE) || params[1] != BOOLEAN_DESCRIPTOR) {
                continue
            }
            val used = call.registersUsed
            if (used.size != 3) continue
            if (instructions.valueReachesRegister(newIndex, argsReg, callIndex, used[1])) {
                pushCandidates += methodRef
            }
        }
    }

    return requireExactlyOne(
        "NewX Navigator.push interface method in $eventHandler",
        pushCandidates.distinctBy { it.toString() },
    ) { ref -> ref.toString() }
}

internal fun resolveNavigatorPushImplementations(
    candidateClasses: Iterable<ClassDef>,
    navigatorPush: MethodReference,
    classByType: (String) -> ClassDef?,
): List<Method> {
    val expectedParams = navigatorPush.parameterTypes.map(CharSequence::toString)
    val implementations =
        candidateClasses
            .distinctBy { it.type }
            .filter { classDef ->
                !AccessFlags.INTERFACE.isSet(classDef.accessFlags) &&
                    classImplementsInterface(classDef, navigatorPush.definingClass, classByType)
            }.flatMap { classDef ->
                classDef.methods.filter { method ->
                    method.name == navigatorPush.name &&
                        method.returnType == navigatorPush.returnType &&
                        method.parameterTypes.map(CharSequence::toString) == expectedParams &&
                        method.implementation != null &&
                        !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
                        !AccessFlags.STATIC.isSet(method.accessFlags)
                }
            }
    if (implementations.isEmpty()) {
        throw PatchException("Expected at least one concrete NewX Navigator.push implementation for $navigatorPush")
    }
    return implementations
}

/**
 * Intercepts `Navigator.push(args, replace)` at method entry and short-circuits when `args` is a
 * blocked search screen route and the `Hide search bar` setting is enabled.
 *
 * Non-search routes take the fast `instance-of` fallthrough straight to the original body without
 * touching `SettingsRegistry`.
 */
internal fun injectBlockSearchRoutesHook(
    method: MutableMethod,
    settingId: String,
    argsDescriptor: String,
    blockedRouteDescriptors: List<String>,
) {
    if (blockedRouteDescriptors.isEmpty()) {
        throw PatchException("NewX hide search bar requires at least one blocked route descriptor")
    }
    if (AccessFlags.STATIC.isSet(method.accessFlags) || method.parameterTypes.size != 2) {
        throw PatchException("Unexpected NewX Navigator.push method shape: $method")
    }
    val thisParamReg = method.p0Register
    val argsParamReg = thisParamReg + 1
    val replaceParamReg = thisParamReg + 2

    method.insertHook(
        index = 0,
        excludedRegisters = listOf(thisParamReg, argsParamReg, replaceParamReg),
        relocateBranchTargets = false,
    ) {
        val scratchReg = scratchRegister(RegisterLimit.FOUR_BIT)
        val argsReg =
            if (argsParamReg <= 15) {
                argsParamReg
            } else {
                scratchRegister(RegisterLimit.FOUR_BIT).also { dst ->
                    move(dst, argsParamReg, argsDescriptor)
                }
            }

        blockedRouteDescriptors.forEach { routeDescriptor ->
            instanceOf(scratchReg, argsReg, routeDescriptor)
            ifNez(scratchReg, Target.Local(CHECK_SETTING_LABEL))
        }
        goto(Target.Original)

        label(CHECK_SETTING_LABEL)
        constString(scratchReg, settingId)
        invokeStatic(methodReference(SETTINGS_GET_BOOLEAN_METHOD), scratchReg)
        moveResult(scratchReg, BOOLEAN_DESCRIPTOR)
        ifEqz(scratchReg, Target.Original)
        returnVoid()
    }
}

internal fun MutableClass.ensureEntryScratchRegisters(
    original: MutableMethod,
    minimumLocals: Int,
): MutableMethod {
    val currentLocals = original.p0Register
    if (currentLocals >= minimumLocals) return original
    val additional = minimumLocals - currentLocals
    val expanded = original.cloneMutable(additionalRegisters = additional)
    methods.remove(original)
    methods.add(expanded)
    return expanded
}

private fun isClickableSharedSearchBar(method: Method): Boolean {
    if (!isStaticComposeVoidMethod(method)) return false
    val params = method.parameterDescriptors()
    val hasDirectOwnerOrTextFieldParam =
        isDirectPackageMember(method.definingClass, TEXTFIELD_SCOPE) ||
            params.any { it.startsWith(TEXTFIELD_SCOPE) }
    return hasDirectOwnerOrTextFieldParam &&
        MODIFIER_DESCRIPTOR in params &&
        FUNCTION_ZERO_DESCRIPTOR in params &&
        STRING_DESCRIPTOR in params &&
        BOOLEAN_DESCRIPTOR in params &&
        params.none { it.startsWith(TEXT_INPUT_PACKAGE_PREFIX) }
}

private fun isEditableSharedSearchBar(method: Method): Boolean {
    if (!isStaticComposeVoidMethod(method)) return false
    val params = method.parameterDescriptors()
    return MODIFIER_DESCRIPTOR in params &&
        FUNCTION_ZERO_DESCRIPTOR in params &&
        STRING_DESCRIPTOR in params &&
        BOOLEAN_DESCRIPTOR in params &&
        params.any { it.startsWith(TEXT_INPUT_PACKAGE_PREFIX) }
}

private fun isEditableFilteredSearchBar(method: Method): Boolean {
    if (!isStaticComposeVoidMethod(method)) return false
    val params = method.parameterDescriptors()
    return MODIFIER_DESCRIPTOR in params &&
        LIST_DESCRIPTOR in params &&
        STRING_DESCRIPTOR in params &&
        FUNCTION_ZERO_DESCRIPTOR in params &&
        FUNCTION_ONE_DESCRIPTOR in params &&
        params.any { it.startsWith(TEXT_INPUT_PACKAGE_PREFIX) }
}

private fun isClickableFilteredSearchBar(method: Method): Boolean {
    if (!isStaticComposeVoidMethod(method)) return false
    val params = method.parameterDescriptors()
    if (isDirectPackageMember(method.definingClass, SEARCH_FILTER_SCOPE)) {
        return MODIFIER_DESCRIPTOR in params &&
            LIST_DESCRIPTOR in params &&
            STRING_DESCRIPTOR in params &&
            BOOLEAN_DESCRIPTOR in params &&
            FUNCTION_ZERO_DESCRIPTOR in params &&
            FUNCTION_ONE_DESCRIPTOR in params &&
            params.none { it.startsWith(TEXT_INPUT_PACKAGE_PREFIX) }
    }
    return params.size == 10 &&
        params.count { it == MODIFIER_DESCRIPTOR } == 1 &&
        params.count { it == LIST_DESCRIPTOR } == 1 &&
        params.count { it == STRING_DESCRIPTOR } == 1 &&
        params.count { it == BOOLEAN_DESCRIPTOR } == 2 &&
        params.count { it == FUNCTION_ZERO_DESCRIPTOR } == 1 &&
        params.count { it == FUNCTION_ONE_DESCRIPTOR } == 2 &&
        params.count { it == COMPOSER_DESCRIPTOR } == 1 &&
        params.count { it == INTEGER_DESCRIPTOR } == 1
}

private fun isStaticComposeVoidMethod(method: Method): Boolean {
    if (!AccessFlags.STATIC.isSet(method.accessFlags)) return false
    if (method.returnType != VOID_DESCRIPTOR) return false
    if (method.implementation == null) return false
    val params = method.parameterDescriptors()
    return params.count { it == COMPOSER_DESCRIPTOR } == 1 && INTEGER_DESCRIPTOR in params
}

private fun isDirectPackageMember(
    typeDescriptor: String,
    packagePrefix: String,
): Boolean =
    typeDescriptor.startsWith(packagePrefix) &&
        !typeDescriptor.removePrefix(packagePrefix).contains('/')

private fun classImplementsInterface(
    classDef: ClassDef,
    targetInterface: String,
    classByType: (String) -> ClassDef?,
): Boolean {
    val visited = HashSet<String>()
    val queue = ArrayDeque<ClassDef>()
    queue.add(classDef)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (!visited.add(current.type)) continue
        for (iface in current.interfaces) {
            if (iface == targetInterface) return true
            classByType(iface)?.let(queue::add)
        }
        current.superclass?.let { superType ->
            if (superType != "Ljava/lang/Object;") {
                classByType(superType)?.let(queue::add)
            }
        }
    }
    return false
}

private fun MutableClass.requireMutableMethod(
    target: Method,
    label: String,
): MutableMethod =
    requireExactlyOne(
        "$label mutable method in $type for $target",
        methods.filter { candidate -> sameSignature(candidate, target) },
    )

private fun sameSignature(
    left: Method,
    right: Method,
): Boolean =
    left.name == right.name &&
        left.returnType == right.returnType &&
        left.parameterDescriptors() == right.parameterDescriptors()

private fun hasToStringWithExactLiterals(
    classDef: ClassDef,
    vararg literals: String,
): Boolean =
    classDef.methods.any { method ->
        method.name == "toString" &&
            method.parameterTypes.isEmpty() &&
            literals.all { literal -> methodContainsExactString(method, literal) }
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

private fun methodInstantiatesType(
    method: Method,
    typeDescriptor: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        instruction.opcode == Opcode.NEW_INSTANCE &&
            instruction.getReference<TypeReference>()?.type == typeDescriptor
    }
}

private fun methodReferencesType(
    method: Method,
    typeDescriptor: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        val ref = (instruction as? ReferenceInstruction)?.reference ?: return@any false
        when (ref) {
            is TypeReference -> ref.type == typeDescriptor
            is FieldReference -> ref.definingClass == typeDescriptor || ref.type == typeDescriptor
            is MethodReference -> ref.definingClass == typeDescriptor
            else -> false
        }
    }
}
