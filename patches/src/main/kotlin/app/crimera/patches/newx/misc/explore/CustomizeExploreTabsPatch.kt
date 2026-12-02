package app.crimera.patches.newx.misc.explore

import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.OBJECT_MOVE_OPCODES
import app.crimera.patches.common.destinationRegisterOrNull
import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.crimera.patches.newx.models.patchBridge
import app.crimera.patches.newx.models.patchObjectFieldGetter
import app.crimera.patches.newx.models.requireBridge
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.EXPLORE_TAB_FILTER_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.choice
import app.crimera.patches.settings.multiChoice
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.fieldAccess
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
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val X_PACKAGE_SCOPE = "Lcom/x/"
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val STRING_BUILDER_DESCRIPTOR = "Ljava/lang/StringBuilder;"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"
private const val ARRAY_LIST_DESCRIPTOR = "Ljava/util/ArrayList;"

private const val EXPLORE_DATA_LABEL = "Data(explore_page="
private const val EXPLORE_PAGE_LABEL = "Explore_page(urpPageFragment="
private const val URP_PAGE_FRAGMENT_LABEL = "UrpPageFragment(page_body="
private const val PAGE_BODY_TYPENAME_LABEL = "Page_body(__typename="
private const val PAGE_BODY_ON_TIMELINE_LABEL = ", onTimeline="
private const val PAGE_BODY_ON_SEGMENTED_LABEL = ", onSegmentedTimelines="
private const val SEGMENTED_TIMELINES_LABEL = "OnSegmentedTimelines(timelines="
private const val TIMELINE_ID_LABEL = "Timeline(id="
private const val TIMELINE_LABEL_TEXT = ", label_text="
private const val TIMELINE_TIMELINE_LABEL = ", timeline="
private const val TIMELINE_SCRIBE_CONFIG_LABEL = ", scribe_config="
private const val SCRIBE_CONFIG_PAGE_LABEL = "Scribe_config(page="
private const val SCRIBE_CONFIG_SECTION_LABEL = ", section="

private const val UNPACKER_LOOKBACK_WINDOW = 12

private const val FILTER_EXPLORE_PAGE_METHOD =
    "$EXPLORE_TAB_FILTER_DESCRIPTOR->filterExplorePage($OBJECT_DESCRIPTOR)$OBJECT_DESCRIPTOR"

private val EXPLORE_TAB_OPTIONS =
    listOf(
        "for_you" to "piko_newx_explore_tab_for_you",
        "trending" to "piko_newx_explore_tab_trending",
        "news" to "piko_newx_explore_tab_news",
        "sports" to "piko_newx_explore_tab_sports",
        "entertainment" to "piko_newx_explore_tab_entertainment",
        "fun" to "piko_newx_explore_tab_fun",
    )

internal enum class PageBodyFieldSlot {
    TYPENAME,
    ON_TIMELINE,
    ON_SEGMENTED_TIMELINES,
}

internal data class ResolvedExplorePageModels(
    val exploreQueryDataDescriptor: String,
    val explorePageField: FieldReference,
    val explorePageDescriptor: String,
    val urpPageFragmentField: FieldReference,
    val urpPageFragmentDescriptor: String,
    val pageBodyField: FieldReference,
    val urpPageFragmentConstructor: MethodReference,
    val pageBodyDescriptor: String,
    val pageBodyTypenameField: FieldReference,
    val pageBodyOnTimelineField: FieldReference,
    val pageBodyOnSegmentedTimelinesField: FieldReference,
    val pageBodyConstructor: MethodReference,
    val pageBodyConstructorOrder: List<PageBodyFieldSlot>,
    val onSegmentedTimelinesDescriptor: String,
    val segmentedTimelinesField: FieldReference,
    val onSegmentedTimelinesConstructor: MethodReference,
    val timelineDescriptor: String,
    val timelineIdField: FieldReference,
    val timelineScribeConfigField: FieldReference,
    val scribeConfigDescriptor: String,
    val scribeConfigSectionField: FieldReference,
)

internal data class ResolvedExploreUnpackerHookSite(
    val insertionIndex: Int,
    val fragmentRegister: Int,
)

@Suppress("unused")
val customizeNewXExploreTabsPatch =
    patch(
        name = "NewX: Customize explore tabs",
        description = "Lets you hide selected tabs on the NewX Explore screen.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXSettings {
            category(Categories.CONTENT) {
                multiChoice(
                    id = "newx.explore.hidden_tabs",
                    strings = settingStrings("piko_newx_explore_tabs"),
                    order = 450,
                    defaultValue = emptySet(),
                    rebootApp = true,
                    options =
                        EXPLORE_TAB_OPTIONS.map { (id, titleResourceName) ->
                            choice(id, titleResourceName)
                        },
                )
            }
        }

        execute {
            val models =
                resolveExplorePageModels(
                    exploreDataCandidates = classDefByStrings(EXPLORE_DATA_LABEL),
                    timelineCandidates = classDefByStrings(TIMELINE_ID_LABEL),
                    classByType = ::classDefByOrNull,
                )

            val unpackerMatches =
                Fingerprint(
                    definingClass = X_PACKAGE_SCOPE,
                    filters =
                        listOf(
                            fieldAccess(
                                opcode = Opcode.IGET_OBJECT,
                                reference = models.explorePageField,
                            ),
                            fieldAccess(
                                opcode = Opcode.IGET_OBJECT,
                                reference = models.urpPageFragmentField,
                            ),
                        ),
                ).scopedMatchAll()
            val unpackerMatch =
                requireExactlyOne(
                    "NewX Explore page unpacker method",
                    unpackerMatches,
                ) { match -> match.originalMethod.toString() }

            val hookSite = resolveExploreUnpackerHookSite(unpackerMatch.originalMethod, models)
            injectExploreTabsFilterHook(
                method = unpackerMatch.method,
                hookSite = hookSite,
                urpPageFragmentDescriptor = models.urpPageFragmentDescriptor,
            )
            patchExploreTabFilterBridges(models)
        }
    }

internal fun resolveExplorePageModels(
    exploreDataCandidates: Iterable<ClassDef>,
    timelineCandidates: Iterable<ClassDef>,
    classByType: (String) -> ClassDef?,
): ResolvedExplorePageModels {
    val exploreDataClass =
        requireExactlyOne(
            "NewX ExploreQuery.Data model",
            exploreDataCandidates.filter { classDef ->
                hasToStringWithLiterals(classDef, EXPLORE_DATA_LABEL)
            },
        ) { classDef -> classDef.type }
    val exploreDataToString = requireToStringMethod(exploreDataClass, "NewX ExploreQuery.Data")
    val explorePageField =
        requirePublicInstanceField(
            owner = exploreDataClass,
            field = resolveToStringField(exploreDataToString, EXPLORE_DATA_LABEL, classByType),
            semanticName = "ExploreQuery.Data.explore_page",
        )

    val explorePageClass =
        classByType(explorePageField.type)
            ?: throw PatchException("NewX Explore_page model class was not found: ${explorePageField.type}")
    val explorePageToString = requireToStringMethod(explorePageClass, "NewX Explore_page")
    requireToStringLiterals(explorePageToString, EXPLORE_PAGE_LABEL)
    val urpPageFragmentField =
        requirePublicInstanceField(
            owner = explorePageClass,
            field = resolveToStringField(explorePageToString, EXPLORE_PAGE_LABEL, classByType),
            semanticName = "Explore_page.urpPageFragment",
        )

    val urpPageFragmentClass =
        classByType(urpPageFragmentField.type)
            ?: throw PatchException("NewX UrpPageFragment model class was not found: ${urpPageFragmentField.type}")
    val urpPageFragmentToString = requireToStringMethod(urpPageFragmentClass, "NewX UrpPageFragment")
    requireToStringLiterals(urpPageFragmentToString, URP_PAGE_FRAGMENT_LABEL)
    val pageBodyField =
        requirePublicInstanceField(
            owner = urpPageFragmentClass,
            field = resolveToStringField(urpPageFragmentToString, URP_PAGE_FRAGMENT_LABEL, classByType),
            semanticName = "UrpPageFragment.page_body",
        )
    val urpPageFragmentConstructor =
        requirePublicConstructor(
            owner = urpPageFragmentClass,
            expectedParameterTypes = listOf(pageBodyField.type),
            semanticName = "NewX UrpPageFragment primary constructor",
        )

    val pageBodyClass =
        classByType(pageBodyField.type)
            ?: throw PatchException("NewX Page_body model class was not found: ${pageBodyField.type}")
    val pageBodyToString = requireToStringMethod(pageBodyClass, "NewX Page_body")
    requireToStringLiterals(
        pageBodyToString,
        PAGE_BODY_TYPENAME_LABEL,
        PAGE_BODY_ON_TIMELINE_LABEL,
        PAGE_BODY_ON_SEGMENTED_LABEL,
    )
    val pageBodyTypenameField =
        requirePublicInstanceField(
            owner = pageBodyClass,
            field = resolveToStringField(pageBodyToString, PAGE_BODY_TYPENAME_LABEL, classByType),
            semanticName = "Page_body.__typename",
            expectedTypes = setOf(STRING_DESCRIPTOR),
        )
    val pageBodyOnTimelineField =
        requirePublicInstanceField(
            owner = pageBodyClass,
            field = resolveToStringField(pageBodyToString, PAGE_BODY_ON_TIMELINE_LABEL, classByType),
            semanticName = "Page_body.onTimeline",
        )
    val pageBodyOnSegmentedTimelinesField =
        requirePublicInstanceField(
            owner = pageBodyClass,
            field = resolveToStringField(pageBodyToString, PAGE_BODY_ON_SEGMENTED_LABEL, classByType),
            semanticName = "Page_body.onSegmentedTimelines",
        )
    val pageBodyFieldTypes =
        mapOf(
            pageBodyTypenameField.type to PageBodyFieldSlot.TYPENAME,
            pageBodyOnTimelineField.type to PageBodyFieldSlot.ON_TIMELINE,
            pageBodyOnSegmentedTimelinesField.type to PageBodyFieldSlot.ON_SEGMENTED_TIMELINES,
        )
    if (pageBodyFieldTypes.size != 3) {
        throw PatchException(
            "NewX Page_body fields must have distinct types in ${pageBodyClass.type}: " +
                "${pageBodyTypenameField.type}, ${pageBodyOnTimelineField.type}, ${pageBodyOnSegmentedTimelinesField.type}",
        )
    }
    val pageBodyConstructor =
        requireExactlyOne(
            "NewX Page_body primary constructor in ${pageBodyClass.type}",
            pageBodyClass.methods.filter { method ->
                method.name == "<init>" &&
                    AccessFlags.PUBLIC.isSet(method.accessFlags) &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes.map(CharSequence::toString).toSet() == pageBodyFieldTypes.keys
            },
        )
    val pageBodyConstructorOrder =
        pageBodyConstructor.parameterTypes.map { parameterType ->
            pageBodyFieldTypes[parameterType.toString()]
                ?: throw PatchException("Unexpected NewX Page_body constructor parameter type: $parameterType")
        }

    val onSegmentedTimelinesClass =
        classByType(pageBodyOnSegmentedTimelinesField.type)
            ?: throw PatchException(
                "NewX OnSegmentedTimelines model class was not found: ${pageBodyOnSegmentedTimelinesField.type}",
            )
    val onSegmentedTimelinesToString =
        requireToStringMethod(onSegmentedTimelinesClass, "NewX OnSegmentedTimelines")
    requireToStringLiterals(onSegmentedTimelinesToString, SEGMENTED_TIMELINES_LABEL)
    val segmentedTimelinesField =
        requirePublicInstanceField(
            owner = onSegmentedTimelinesClass,
            field = resolveToStringField(onSegmentedTimelinesToString, SEGMENTED_TIMELINES_LABEL, classByType),
            semanticName = "OnSegmentedTimelines.timelines",
            expectedTypes = setOf(ARRAY_LIST_DESCRIPTOR, LIST_DESCRIPTOR),
        )
    val onSegmentedTimelinesConstructor =
        requirePublicConstructor(
            owner = onSegmentedTimelinesClass,
            expectedParameterTypes = listOf(segmentedTimelinesField.type),
            semanticName = "NewX OnSegmentedTimelines primary constructor",
        )

    val timelineClass =
        requireExactlyOne(
            "NewX UrpPageFragment Timeline model",
            timelineCandidates.filter { classDef ->
                hasToStringWithLiterals(
                    classDef,
                    TIMELINE_ID_LABEL,
                    TIMELINE_LABEL_TEXT,
                    TIMELINE_TIMELINE_LABEL,
                    TIMELINE_SCRIBE_CONFIG_LABEL,
                )
            },
        ) { classDef -> classDef.type }
    val timelineToString = requireToStringMethod(timelineClass, "NewX UrpPageFragment Timeline")
    val timelineIdField =
        requirePublicInstanceField(
            owner = timelineClass,
            field = resolveToStringField(timelineToString, TIMELINE_ID_LABEL, classByType),
            semanticName = "Timeline.id",
            expectedTypes = setOf(STRING_DESCRIPTOR),
        )
    val timelineScribeConfigField =
        requirePublicInstanceField(
            owner = timelineClass,
            field = resolveToStringField(timelineToString, TIMELINE_SCRIBE_CONFIG_LABEL, classByType),
            semanticName = "Timeline.scribe_config",
        )

    val scribeConfigClass =
        classByType(timelineScribeConfigField.type)
            ?: throw PatchException("NewX Scribe_config model class was not found: ${timelineScribeConfigField.type}")
    val scribeConfigToString = requireToStringMethod(scribeConfigClass, "NewX Scribe_config")
    requireToStringLiterals(scribeConfigToString, SCRIBE_CONFIG_PAGE_LABEL, SCRIBE_CONFIG_SECTION_LABEL)
    val scribeConfigSectionField =
        requirePublicInstanceField(
            owner = scribeConfigClass,
            field = resolveToStringField(scribeConfigToString, SCRIBE_CONFIG_SECTION_LABEL, classByType),
            semanticName = "Scribe_config.section",
            expectedTypes = setOf(STRING_DESCRIPTOR),
        )

    return ResolvedExplorePageModels(
        exploreQueryDataDescriptor = exploreDataClass.type,
        explorePageField = explorePageField,
        explorePageDescriptor = explorePageClass.type,
        urpPageFragmentField = urpPageFragmentField,
        urpPageFragmentDescriptor = urpPageFragmentClass.type,
        pageBodyField = pageBodyField,
        urpPageFragmentConstructor = urpPageFragmentConstructor,
        pageBodyDescriptor = pageBodyClass.type,
        pageBodyTypenameField = pageBodyTypenameField,
        pageBodyOnTimelineField = pageBodyOnTimelineField,
        pageBodyOnSegmentedTimelinesField = pageBodyOnSegmentedTimelinesField,
        pageBodyConstructor = pageBodyConstructor,
        pageBodyConstructorOrder = pageBodyConstructorOrder,
        onSegmentedTimelinesDescriptor = onSegmentedTimelinesClass.type,
        segmentedTimelinesField = segmentedTimelinesField,
        onSegmentedTimelinesConstructor = onSegmentedTimelinesConstructor,
        timelineDescriptor = timelineClass.type,
        timelineIdField = timelineIdField,
        timelineScribeConfigField = timelineScribeConfigField,
        scribeConfigDescriptor = scribeConfigClass.type,
        scribeConfigSectionField = scribeConfigSectionField,
    )
}

internal fun resolveExploreUnpackerHookSite(
    method: Method,
    models: ResolvedExplorePageModels,
): ResolvedExploreUnpackerHookSite {
    val instructions =
        method.implementation?.instructions?.toList()
            ?: throw PatchException("NewX Explore unpacker has no instructions: $method")

    val candidates =
        instructions.indices.mapNotNull { index ->
            val fragmentRead = instructions[index]
            if (fragmentRead.opcode != Opcode.IGET_OBJECT) return@mapNotNull null
            val fragmentField = fragmentRead.getReference<FieldReference>() ?: return@mapNotNull null
            if (!sameField(fragmentField, models.urpPageFragmentField)) return@mapNotNull null
            val readOp = fragmentRead as? TwoRegisterInstruction ?: return@mapNotNull null
            val fragmentRegister = readOp.registerA
            val pageRegister = readOp.registerB

            val lookbackStart = maxOf(0, index - UNPACKER_LOOKBACK_WINDOW)
            val hasExplorePageProducer =
                (lookbackStart until index).any { producerIndex ->
                    val producer = instructions[producerIndex]
                    if (producer.opcode != Opcode.IGET_OBJECT) return@any false
                    val producedField = producer.getReference<FieldReference>() ?: return@any false
                    if (!sameField(producedField, models.explorePageField)) return@any false
                    val producerOp = producer as? TwoRegisterInstruction ?: return@any false
                    instructions.valueReachesRegister(
                        producerIndex = producerIndex,
                        sourceRegister = producerOp.registerA,
                        consumerIndex = index,
                        targetRegister = pageRegister,
                    )
                }
            if (!hasExplorePageProducer) return@mapNotNull null

            ResolvedExploreUnpackerHookSite(
                insertionIndex = index + 1,
                fragmentRegister = fragmentRegister,
            )
        }

    val hookSite =
        requireExactlyOne("NewX Explore unpacker hook site in $method", candidates) { candidate ->
            "@${candidate.insertionIndex} v${candidate.fragmentRegister}"
        }
    if (hookSite.fragmentRegister > 15) {
        throw PatchException(
            "NewX Explore unpacker hook requires a 4-bit register, found v${hookSite.fragmentRegister} in $method",
        )
    }
    return hookSite
}

/**
 * Intercepts the unpacked Explore {@code UrpPageFragment} right after it is loaded from
 * {@code Explore_page}. Keeping {@code relocateBranchTargets = false} leaves any null-guard
 * branch on {@code Explore_page} targeting the instruction after the load so null responses skip
 * the filter cleanly.
 */
internal fun injectExploreTabsFilterHook(
    method: MutableMethod,
    hookSite: ResolvedExploreUnpackerHookSite,
    urpPageFragmentDescriptor: String,
) = method.insertHook(
    index = hookSite.insertionIndex,
    excludedRegisters = listOf(hookSite.fragmentRegister),
    relocateBranchTargets = false,
) {
    invokeStatic(methodReference(FILTER_EXPLORE_PAGE_METHOD), hookSite.fragmentRegister)
    moveResult(hookSite.fragmentRegister, OBJECT_DESCRIPTOR)
    checkCast(hookSite.fragmentRegister, urpPageFragmentDescriptor)
}

private fun patchExploreTabFilterBridges(models: ResolvedExplorePageModels) {
    val filterClass = mutableClassDefBy(EXPLORE_TAB_FILTER_DESCRIPTOR)

    filterClass.patchObjectFieldGetter(
        name = "getPageBody",
        ownerDescriptor = models.urpPageFragmentDescriptor,
        field = models.pageBodyField,
        returnType = OBJECT_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getPageBodyTypename",
        ownerDescriptor = models.pageBodyDescriptor,
        field = models.pageBodyTypenameField,
        returnType = STRING_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getPageBodyOnTimeline",
        ownerDescriptor = models.pageBodyDescriptor,
        field = models.pageBodyOnTimelineField,
        returnType = OBJECT_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getOnSegmentedTimelines",
        ownerDescriptor = models.pageBodyDescriptor,
        field = models.pageBodyOnSegmentedTimelinesField,
        returnType = OBJECT_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getTimelinesList",
        ownerDescriptor = models.onSegmentedTimelinesDescriptor,
        field = models.segmentedTimelinesField,
        returnType = LIST_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getTimelineId",
        ownerDescriptor = models.timelineDescriptor,
        field = models.timelineIdField,
        returnType = STRING_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getTimelineScribeConfig",
        ownerDescriptor = models.timelineDescriptor,
        field = models.timelineScribeConfigField,
        returnType = OBJECT_DESCRIPTOR,
    )
    filterClass.patchObjectFieldGetter(
        name = "getScribeConfigSection",
        ownerDescriptor = models.scribeConfigDescriptor,
        field = models.scribeConfigSectionField,
        returnType = STRING_DESCRIPTOR,
    )

    val copyOnSegmented =
        filterClass.requireBridge(
            name = "copyOnSegmentedTimelines",
            parameters = "$OBJECT_DESCRIPTOR$ARRAY_LIST_DESCRIPTOR",
            returnType = OBJECT_DESCRIPTOR,
        )
    copyOnSegmented.patchBridge {
        val receiver = copyOnSegmented.p0Register
        newInstance(receiver, models.onSegmentedTimelinesDescriptor)
        invokeDirect(models.onSegmentedTimelinesConstructor, receiver, receiver + 1)
        returnObject(receiver)
    }

    val copyPageBody =
        filterClass.requireBridge(
            name = "copyPageBody",
            parameters = "$OBJECT_DESCRIPTOR$STRING_DESCRIPTOR$OBJECT_DESCRIPTOR$OBJECT_DESCRIPTOR",
            returnType = OBJECT_DESCRIPTOR,
        )
    copyPageBody.patchBridge {
        val receiver = copyPageBody.p0Register
        val typenameReg = receiver + 1
        val onTimelineReg = receiver + 2
        val onSegmentedReg = receiver + 3
        checkCast(onTimelineReg, models.pageBodyOnTimelineField.type)
        checkCast(onSegmentedReg, models.pageBodyOnSegmentedTimelinesField.type)
        newInstance(receiver, models.pageBodyDescriptor)
        val orderedArgs =
            models.pageBodyConstructorOrder.map { slot ->
                when (slot) {
                    PageBodyFieldSlot.TYPENAME -> typenameReg
                    PageBodyFieldSlot.ON_TIMELINE -> onTimelineReg
                    PageBodyFieldSlot.ON_SEGMENTED_TIMELINES -> onSegmentedReg
                }
            }
        invokeDirect(
            models.pageBodyConstructor,
            receiver,
            orderedArgs[0],
            orderedArgs[1],
            orderedArgs[2],
        )
        returnObject(receiver)
    }

    val copyUrpPageFragment =
        filterClass.requireBridge(
            name = "copyUrpPageFragment",
            parameters = "$OBJECT_DESCRIPTOR$OBJECT_DESCRIPTOR",
            returnType = OBJECT_DESCRIPTOR,
        )
    copyUrpPageFragment.patchBridge {
        val receiver = copyUrpPageFragment.p0Register
        checkCast(receiver + 1, models.pageBodyField.type)
        newInstance(receiver, models.urpPageFragmentDescriptor)
        invokeDirect(models.urpPageFragmentConstructor, receiver, receiver + 1)
        returnObject(receiver)
    }
}

private fun resolveToStringField(
    method: Method,
    label: String,
    classByType: (String) -> ClassDef?,
): FieldReference =
    method.outlinedToStringField(label, classByType) ?: method.fieldForToStringLabel(label)

/**
 * Resolves a field printed immediately after [label] when R8 outlines `StringBuilder` creation
 * into a static formatter helper returning `String` or `StringBuilder`.
 */
private fun Method.outlinedToStringField(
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
                    instructions.valueReachesRegister(index, sourceReg, callIndex, register)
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
            val appendOrder = helperMethod.stringBuilderParameterOrder() ?: return@flatMap emptyList()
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
                    instructions[index].opcode == Opcode.IGET_OBJECT &&
                        instructions[index].getReference<FieldReference>()?.definingClass == definingClass
                }.mapNotNull { index ->
                    instructions[index].getReference<FieldReference>()
                }
            }
        }.distinctBy { field -> field.toString() }

    return requireAtMostOne("NewX outlined toString field for '$label' in $this", candidates)
}

/**
 * Returns parameter slot indices written to a newly constructed `StringBuilder` inside a straight-line
 * static helper (`new StringBuilder(pX).append(pY)...`), or null if the helper does not match.
 */
private fun Method.stringBuilderParameterOrder(): List<Int>? {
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
                    instructions.valueReachesRegister(-1, paramReg, index, valueRegister)
                }.map { (_, slot) -> slot }
        if (sourceSlot.size != 1) return null
        order += sourceSlot[0]
    }
    return order.takeIf { it.isNotEmpty() }
}

private fun List<Instruction>.valueReachesRegister(
    producerIndex: Int,
    sourceRegister: Int,
    consumerIndex: Int,
    targetRegister: Int,
): Boolean {
    if (producerIndex >= consumerIndex) return false
    val aliases = linkedSetOf(sourceRegister)
    for (index in (producerIndex + 1) until consumerIndex) {
        val instruction = this[index]
        if (instruction.opcode in OBJECT_MOVE_OPCODES) {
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

private fun hasToStringWithLiterals(
    classDef: ClassDef,
    vararg literals: String,
): Boolean =
    classDef.methods.any { method ->
        method.name == "toString" &&
            method.parameterTypes.isEmpty() &&
            literals.all { literal -> methodContainsExactString(method, literal) }
    }

private fun requireToStringMethod(
    classDef: ClassDef,
    label: String,
): Method =
    requireExactlyOne(
        "$label toString in ${classDef.type}",
        classDef.methods.filter { method ->
            method.name == "toString" && method.parameterTypes.isEmpty()
        },
    )

private fun requireToStringLiterals(
    method: Method,
    vararg literals: String,
) {
    val missing = literals.filterNot { literal -> methodContainsExactString(method, literal) }
    if (missing.isNotEmpty()) {
        throw PatchException("Method $method is missing expected toString literals: $missing")
    }
}

private fun requirePublicInstanceField(
    owner: ClassDef,
    field: FieldReference,
    semanticName: String,
    expectedTypes: Set<String>? = null,
): FieldReference {
    if (field.definingClass != owner.type ||
        owner.fields.none { candidate ->
            candidate.name == field.name &&
                candidate.type == field.type &&
                AccessFlags.PUBLIC.isSet(candidate.accessFlags) &&
                !AccessFlags.STATIC.isSet(candidate.accessFlags)
        }
    ) {
        throw PatchException(
            "NewX $semanticName must be a public instance field on ${owner.type}: $field",
        )
    }
    if (expectedTypes != null && field.type !in expectedTypes) {
        throw PatchException(
            "NewX $semanticName expected type in $expectedTypes, found ${field.type}: $field",
        )
    }
    return field
}

private fun requirePublicConstructor(
    owner: ClassDef,
    expectedParameterTypes: List<String>,
    semanticName: String,
): MethodReference =
    requireExactlyOne(
        "$semanticName in ${owner.type}",
        owner.methods.filter { method ->
            method.name == "<init>" &&
                AccessFlags.PUBLIC.isSet(method.accessFlags) &&
                method.parameterTypes.map(CharSequence::toString) == expectedParameterTypes
        },
    )

private fun sameField(
    left: FieldReference,
    right: FieldReference,
): Boolean =
    left.definingClass == right.definingClass &&
        left.name == right.name &&
        left.type == right.type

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
