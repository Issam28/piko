/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.premium

import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.destinationRegisterOrNull
import app.crimera.patches.common.parameterDescriptors
import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAllOrNull
import app.crimera.patches.newx.misc.featureflags.featureFlagPatch
import app.crimera.patches.newx.misc.inlineactions.controlFlowEdges
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SETTINGS_REGISTRY_DESCRIPTOR
import app.crimera.patches.newx.utils.setNewXFeatureFlag
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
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

private const val MODELS_SCOPE = "Lcom/x/models/"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val STRING_BUILDER_DESCRIPTOR = "Ljava/lang/StringBuilder;"
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val LONG_BOXED_DESCRIPTOR = "Ljava/lang/Long;"
private const val HIDE_SUBSCRIPTIONS_SETTING_ID = "newx.content.hide_subscriptions"
private const val SETTINGS_GET_BOOLEAN_OR_DEFAULT =
    "$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault(${STRING_DESCRIPTOR}Z)Z"

private const val FRIENDSHIP_PREFIX = "Friendship(isFollowedByMe="
private const val FRIENDSHIP_SUPER_FOLLOWING_ME = ", isSuperFollowingMe="
private const val FRIENDSHIP_SUPER_FOLLOWED_BY_ME = ", isSuperFollowedByMe="
private const val FRIENDSHIP_SUPER_FOLLOW_ELIGIBLE = ", isSuperFollowEligible="
private const val FRIENDSHIP_PRIVATELY_SUPER_FOLLOWING = ", isPrivatelySuperFollowing="

private const val RELATIONSHIP_COUNTS_PREFIX = "RelationshipCounts(following="
private const val RELATIONSHIP_COUNTS_SUPER_FOLLOWERS = ", superFollowers="
private const val RELATIONSHIP_COUNTS_SUBSCRIPTIONS = ", subscriptions="

private const val PROFILE_USER_PREFIX = "ProfileUser(id="
private const val PROFILE_USER_CAN_RECEIVE_GIFT = ", canReceiveGift="

/**
 * Boolean feature switches that gate X Premium / Creator Subscription surfaces, upsells,
 * monetization items, subscribed tabs, app-load paywalls, ComPlat store fetches, and Play
 * Store in-app subscription prompts. None of these break media downloads, theme/accent colors,
 * or non-subscription functionality.
 */
internal val SUBSCRIPTION_FEATURE_FLAGS_DISABLED =
    listOf(
        // Core subscription / paywall / drawer / settings / monetization / gifting / composer controls.
        "subscriptions_enabled",
        "subscriptions_dash_item_enabled",
        "paywall_enabled",
        "creator_monetization_dashboard_enabled",
        "android_timeline_subscribed_tab_enabled",
        "subscriptions_feature_can_gift_premium",
        "subscriptions_premium_hub_x_subscription_card_enabled",
        "subscriptions_per_post_in_thread",
        "conversation_controls_my_subscribers_enabled",
        "super_follow_android_redeem_reconciliation_enabled",
        // Profile, drawer, home, composer, bookmarks, highlights, ad-dismiss, boost, and Grok upsells.
        "subscriptions_upsell_visitor_verified_profile",
        "subscriptions_upsells_verified_profile_visitor_upsell_enabled",
        "subscriptions_upsells_verified_profile_visitor_upsell_redesign_enabled",
        "subscriptions_upsells_get_verified_profile",
        "subscriptions_upsells_get_verified_profile_card",
        "subscriptions_upsells_get_verified_profile_discount_own_enabled",
        "subscriptions_upsells_get_verified_profile_discount_visitor_enabled",
        "subscriptions_upsells_get_verified_profile_rotation_enabled",
        "subscriptions_upsells_drawer_offer_pill_enabled",
        "subscriptions_upsells_first_period_price_drawer_enabled",
        "subscriptions_upsells_get_verified_drawer_card_enabled",
        "subscriptions_upsells_get_verified_drawer_card_discount_enabled",
        "subscriptions_upsells_get_verified_drawer_pill_enabled",
        "subscriptions_upsells_premium_home_nav_enabled",
        "subscriptions_upsells_premium_home_nav_offer_enabled",
        "subscriptions_upsells_first_period_price_home_nav_enabled",
        "subscriptions_upsells_home_nav_upgrade_cadence_enabled",
        "subscriptions_upsells_4k_video_upload_composer_enabled",
        "subscriptions_upsells_articles_post_composer_promo_variant_enabled",
        "subscriptions_upsells_first_period_price_composer_enabled",
        "subscriptions_upsells_long_video_upload_composer_enabled",
        "subscriptions_upsells_bookmark_folders_enabled",
        "subscriptions_upsells_highlights_enabled",
        "subscriptions_upsells_quick_display_settings",
        "subscriptions_upsells_first_period_price_grok_bot_enabled",
        "x_lite_dismiss_ad_premium_upsell_enabled",
        "x_lite_quick_promote_premium_paywall_enabled",
        "grok_android_usage_limit_x_subscription_switch_enabled",
        "grok_android_webview_usage_limit_x_subscription_switch_enabled",
        "grok_bot_usage_x_subscription_switch_enabled",
        "grok_android_credit_top_up_discount_upsells_enabled",
        "grok_bot_cart_subscribe_checkout_enabled",
        // ComPlat subscription store, app-load paywalls, paywall WebView prewarm, and Play messaging.
        "complat_enabled",
        "complat_entitled_enabled",
        "complat_management_enabled",
        "complat_app_open_paywall_bf_channel_enabled",
        "complat_webview_direct_paywall_prewarm_enabled",
        "premium_paywall_on_app_load_journey_enabled",
        "premium_paywall_on_app_load_await_webview_enabled",
        "premium_paywall_on_app_load_open_on_webview_timeout_enabled",
        "subscriptions_play_in_app_messaging_enabled",
        "subscriptions_play_in_app_retention_messaging_enabled",
        "subscriptions_play_in_app_management_enabled",
        "subscriptions_play_purchase_owner_check_enabled",
    )

private val IGET_OPCODES =
    setOf(
        Opcode.IGET,
        Opcode.IGET_WIDE,
        Opcode.IGET_OBJECT,
        Opcode.IGET_BOOLEAN,
        Opcode.IGET_BYTE,
        Opcode.IGET_CHAR,
        Opcode.IGET_SHORT,
    )

private val MOVE_OPCODES =
    setOf(
        Opcode.MOVE,
        Opcode.MOVE_FROM16,
        Opcode.MOVE_16,
        Opcode.MOVE_WIDE,
        Opcode.MOVE_WIDE_FROM16,
        Opcode.MOVE_WIDE_16,
        Opcode.MOVE_OBJECT,
        Opcode.MOVE_OBJECT_FROM16,
        Opcode.MOVE_OBJECT_16,
    )

private object FriendshipToStringFingerprint : Fingerprint(
    definingClass = MODELS_SCOPE,
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters =
        listOf(
            string(FRIENDSHIP_PREFIX),
            string(FRIENDSHIP_SUPER_FOLLOWING_ME),
            string(FRIENDSHIP_SUPER_FOLLOWED_BY_ME),
            string(FRIENDSHIP_SUPER_FOLLOW_ELIGIBLE),
            string(FRIENDSHIP_PRIVATELY_SUPER_FOLLOWING),
        ),
)

private object RelationshipCountsToStringFingerprint : Fingerprint(
    definingClass = MODELS_SCOPE,
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters =
        listOf(
            string(RELATIONSHIP_COUNTS_PREFIX),
            string(RELATIONSHIP_COUNTS_SUPER_FOLLOWERS),
            string(RELATIONSHIP_COUNTS_SUBSCRIPTIONS),
        ),
)

private object ProfileUserToStringFingerprint : Fingerprint(
    definingClass = MODELS_SCOPE,
    name = "toString",
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters =
        listOf(
            string(PROFILE_USER_PREFIX),
            string(PROFILE_USER_CAN_RECEIVE_GIFT),
        ),
)

private sealed interface TrackedAppendValue {
    data class Literal(val text: String) : TrackedAppendValue
    data class OwnerField(val field: FieldReference) : TrackedAppendValue
}

private fun String.registerWidth(): Int = if (this == "J" || this == "D") 2 else 1

private fun Instruction.isStaticInvoke(): Boolean =
    opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE

private fun Instruction.isDirectOrVirtualInvoke(): Boolean =
    opcode == Opcode.INVOKE_DIRECT ||
        opcode == Opcode.INVOKE_DIRECT_RANGE ||
        opcode == Opcode.INVOKE_VIRTUAL ||
        opcode == Opcode.INVOKE_VIRTUAL_RANGE

private fun MethodReference.isStringBuilderInitWithString(): Boolean =
    definingClass == STRING_BUILDER_DESCRIPTOR &&
        name == "<init>" &&
        parameterTypes.map(CharSequence::toString) == listOf(STRING_DESCRIPTOR)

private fun MethodReference.isStringBuilderAppend(): Boolean =
    definingClass == STRING_BUILDER_DESCRIPTOR &&
        name == "append" &&
        parameterTypes.size == 1 &&
        returnType == STRING_BUILDER_DESCRIPTOR

private fun extractHelperAppends(
    helper: Method,
    argumentValuesByParamIndex: Map<Int, TrackedAppendValue>,
): List<TrackedAppendValue>? {
    if (!AccessFlags.STATIC.isSet(helper.accessFlags)) return null
    val impl = helper.implementation ?: return null
    val code = impl.instructions.toList()
    if (code.any { it is OffsetInstruction } || impl.tryBlocks.isNotEmpty()) return null

    val paramDescriptors = helper.parameterDescriptors()
    val paramRegisterStart = impl.registerCount - paramDescriptors.sumOf(String::registerWidth)
    val registerValues = mutableMapOf<Int, TrackedAppendValue>()
    var cursor = paramRegisterStart
    paramDescriptors.forEachIndexed { index, descriptor ->
        argumentValuesByParamIndex[index]?.let { value ->
            registerValues[cursor] = value
        }
        cursor += descriptor.registerWidth()
    }

    val appended = mutableListOf<TrackedAppendValue>()
    var sawStringBuilderOp = false
    for (instruction in code) {
        when {
            instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO -> {
                val reg = (instruction as? OneRegisterInstruction)?.registerA ?: continue
                val text = instruction.getReference<StringReference>()?.string ?: continue
                registerValues[reg] = TrackedAppendValue.Literal(text)
            }
            instruction.opcode in MOVE_OPCODES -> {
                val move = instruction as? TwoRegisterInstruction ?: continue
                val value = registerValues[move.registerB]
                if (value != null) registerValues[move.registerA] = value else registerValues.remove(move.registerA)
            }
            instruction.isDirectOrVirtualInvoke() -> {
                val ref = instruction.getReference<MethodReference>() ?: continue
                if (ref.isStringBuilderInitWithString() || ref.isStringBuilderAppend()) {
                    sawStringBuilderOp = true
                    val argReg = instruction.registersUsed.getOrNull(1)
                    if (argReg != null) {
                        registerValues[argReg]?.let { appended += it }
                    }
                }
            }
            else -> {
                instruction.destinationRegisterOrNull()?.let { dest ->
                    registerValues.remove(dest)
                }
            }
        }
    }
    return if (sawStringBuilderOp) appended else null
}

/**
 * Reconstructs the exact sequence of string literals and owner fields appended by a straight-line
 * Kotlin `toString()` method, flattening R8-outlined static `StringBuilder` helpers (including
 * paired helpers whose trailing label is followed by a field read in the next helper call).
 */
internal fun Method.resolveFieldsByToStringLabels(
    labels: Collection<String>,
    classByType: (String) -> ClassDef?,
): Map<String, FieldReference> {
    val impl =
        implementation
            ?: throw PatchException("NewX model toString has no implementation: $this")
    val code = impl.instructions.toList()
    if (code.any { it is OffsetInstruction } || impl.tryBlocks.isNotEmpty()) {
        throw PatchException("NewX model toString must be straight-line for label proof: $this")
    }
    val receiverRegister = p0Register
    val registerValues = mutableMapOf<Int, TrackedAppendValue>()
    val appended = mutableListOf<TrackedAppendValue>()

    for (instruction in code) {
        when {
            instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO -> {
                val reg = (instruction as? OneRegisterInstruction)?.registerA ?: continue
                val text = instruction.getReference<StringReference>()?.string ?: continue
                registerValues[reg] = TrackedAppendValue.Literal(text)
            }
            instruction.opcode in IGET_OPCODES -> {
                val read = instruction as? TwoRegisterInstruction ?: continue
                val field = instruction.getReference<FieldReference>()
                if (read.registerB == receiverRegister && field?.definingClass == definingClass) {
                    registerValues[read.registerA] = TrackedAppendValue.OwnerField(field)
                } else {
                    registerValues.remove(read.registerA)
                }
            }
            instruction.opcode in MOVE_OPCODES -> {
                val move = instruction as? TwoRegisterInstruction ?: continue
                val value = registerValues[move.registerB]
                if (value != null) registerValues[move.registerA] = value else registerValues.remove(move.registerA)
            }
            instruction.isDirectOrVirtualInvoke() -> {
                val ref = instruction.getReference<MethodReference>() ?: continue
                if (ref.isStringBuilderInitWithString() || ref.isStringBuilderAppend()) {
                    val argReg = instruction.registersUsed.getOrNull(1)
                    if (argReg != null) {
                        registerValues[argReg]?.let { appended += it }
                    }
                }
            }
            instruction.isStaticInvoke() -> {
                val ref = instruction.getReference<MethodReference>() ?: continue
                if (ref.returnType !in setOf(STRING_BUILDER_DESCRIPTOR, STRING_DESCRIPTOR, "V")) continue
                val helperOwner = classByType(ref.definingClass) ?: continue
                val helper =
                    requireAtMostOne(
                        "NewX toString helper $ref",
                        helperOwner.methods.filter { candidate ->
                            candidate.name == ref.name &&
                                candidate.returnType == ref.returnType &&
                                candidate.parameterDescriptors() == ref.parameterTypes.map(CharSequence::toString)
                        },
                    ) ?: continue
                val argRegs = instruction.registersUsed
                val paramTypes = ref.parameterTypes.map(CharSequence::toString)
                val argumentValues = mutableMapOf<Int, TrackedAppendValue>()
                var regCursor = 0
                paramTypes.forEachIndexed { paramIndex, descriptor ->
                    val argReg = argRegs.getOrNull(regCursor)
                    if (argReg != null) {
                        registerValues[argReg]?.let { value ->
                            argumentValues[paramIndex] = value
                        }
                    }
                    regCursor += descriptor.registerWidth()
                }
                extractHelperAppends(helper, argumentValues)?.let { helperAppends ->
                    appended += helperAppends
                }
            }
            else -> {
                instruction.destinationRegisterOrNull()?.let { dest ->
                    registerValues.remove(dest)
                }
            }
        }
    }

    return labels.associateWith { label ->
        val labelIndex =
            requireExactlyOne(
                "NewX toString label '$label' in $this",
                appended.indices.filter { idx ->
                    (appended[idx] as? TrackedAppendValue.Literal)?.text == label
                },
            )
        val fieldEntry =
            appended.getOrNull(labelIndex + 1) as? TrackedAppendValue.OwnerField
                ?: throw PatchException(
                    "NewX toString label '$label' in $this is not immediately followed by an owner field " +
                        "(found ${appended.getOrNull(labelIndex + 1)})",
                )
        fieldEntry.field
    }
}

private fun Instruction.writesInstanceField(field: FieldReference): Boolean =
    (opcode == Opcode.IPUT_BOOLEAN || opcode == Opcode.IPUT_OBJECT) &&
        getReference<FieldReference>()?.let { ref ->
            ref.definingClass == field.definingClass &&
                ref.name == field.name &&
                ref.type == field.type
        } == true

private fun Instruction.writesRegister(register: Int): Boolean {
    val dest = destinationRegisterOrNull() ?: return false
    if (dest == register) return true
    return opcode.setsWideRegister() && dest + 1 == register
}

/**
 * Resolves `ProfileUser.isActiveCreator` by finding the unique boolean field written on
 * `ProfileUser` directly from `Friendship.isSuperFollowEligible` inside a `ProfileUser` constructor.
 */
internal fun resolveProfileUserActiveCreatorField(
    profileUserClass: ClassDef,
    superFollowEligibleField: FieldReference,
): FieldReference {
    val candidates = mutableListOf<FieldReference>()
    for (method in profileUserClass.methods) {
        if (method.name != "<init>" || AccessFlags.STATIC.isSet(method.accessFlags)) continue
        val code = method.implementation?.instructions?.toList() ?: continue
        for (index in 0 until code.size - 1) {
            val read = code[index]
            if (read.opcode != Opcode.IGET_BOOLEAN) continue
            val readRef = read.getReference<FieldReference>() ?: continue
            if (readRef.definingClass != superFollowEligibleField.definingClass ||
                readRef.name != superFollowEligibleField.name ||
                readRef.type != superFollowEligibleField.type
            ) {
                continue
            }
            val readReg = (read as? TwoRegisterInstruction)?.registerA ?: continue
            val write = code[index + 1]
            if (write.opcode != Opcode.IPUT_BOOLEAN) continue
            val writeInsn = write as? TwoRegisterInstruction ?: continue
            if (writeInsn.registerA != readReg) continue
            val writtenField = write.getReference<FieldReference>() ?: continue
            if (writtenField.definingClass == profileUserClass.type && writtenField.type == "Z") {
                candidates += writtenField
            }
        }
    }
    return requireExactlyOne(
        "NewX ProfileUser isActiveCreator field initialized from $superFollowEligibleField",
        candidates.distinctBy(FieldReference::toString),
    )
}

/**
 * Hooks every exit (`return-void`) of every instance constructor on [ownerClass] that directly
 * assigns all [fieldsToClear], zeroing/nulling those fields when `hide_subscriptions` is enabled.
 */
private fun clearFieldsInModelConstructors(
    ownerClass: MutableClass,
    modelLabel: String,
    fieldsToClear: List<FieldReference>,
) {
    val targetConstructors =
        ownerClass.methods.filter { method ->
            method.name == "<init>" &&
                !AccessFlags.STATIC.isSet(method.accessFlags) &&
                method.returnType == "V" &&
                method.implementation?.instructions?.let { code ->
                    fieldsToClear.all { field -> code.any { it.writesInstanceField(field) } }
                } == true
        }
    if (targetConstructors.isEmpty()) {
        throw PatchException("No $modelLabel constructor directly writes $fieldsToClear in ${ownerClass.type}")
    }

    targetConstructors.forEach { constructor ->
        clearFieldsBeforeConstructorReturns(constructor, modelLabel, fieldsToClear)
    }
}

private fun List<Instruction>.indicesReaching(
    targetIndex: Int,
    tryBlocks: List<com.android.tools.smali.dexlib2.iface.TryBlock<out com.android.tools.smali.dexlib2.iface.ExceptionHandler>>,
): Set<Int> {
    val edges =
        controlFlowEdges(tryBlocks)
            ?: throw PatchException("Could not decode control-flow edges for constructor exit check")
    val predecessors = HashMap<Int, MutableList<Int>>()
    for (from in indices) {
        for (edge in edges[from]) {
            predecessors.getOrPut(edge.target) { mutableListOf() }.add(from)
        }
    }
    val visited = HashSet<Int>()
    val queue = ArrayDeque<Int>()
    visited.add(targetIndex)
    queue.add(targetIndex)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (pred in predecessors[current].orEmpty()) {
            if (visited.add(pred)) {
                queue.add(pred)
            }
        }
    }
    return visited
}

private fun clearFieldsBeforeConstructorReturns(
    constructor: MutableMethod,
    modelLabel: String,
    fieldsToClear: List<FieldReference>,
) {
    val impl =
        constructor.implementation
            ?: throw PatchException("$modelLabel constructor has no implementation: $constructor")
    if (impl.registerCount < 3) {
        throw PatchException("$modelLabel constructor has fewer than 3 registers (${impl.registerCount}): $constructor")
    }
    val selfRegister = constructor.p0Register
    val instructions = constructor.instructions.toList()
    val returnIndices =
        instructions.indices.filter { index -> instructions[index].opcode == Opcode.RETURN_VOID }
    if (returnIndices.isEmpty()) {
        throw PatchException("$modelLabel constructor has no return-void instruction: $constructor")
    }
    returnIndices.forEach { returnIndex ->
        val reaching = instructions.indicesReaching(returnIndex, impl.tryBlocks)
        if (reaching.any { idx -> idx != returnIndex && instructions[idx].writesRegister(selfRegister) }) {
            throw PatchException(
                "$modelLabel constructor rewrites receiver v$selfRegister on a path to return $returnIndex: $constructor",
            )
        }
    }

    // Patch in descending order so earlier return indices stay valid.
    returnIndices.sortedDescending().forEach { returnIndex ->
        constructor.insertHook(
            index = returnIndex,
            relocateBranchTargets = true,
        ) {
            val self = scratchRegister(RegisterLimit.FOUR_BIT)
            val key = scratchRegister(RegisterLimit.FOUR_BIT)
            val flag = scratchRegister(RegisterLimit.FOUR_BIT)
            if (self != selfRegister) {
                move(self, selfRegister, OBJECT_DESCRIPTOR)
            }
            constString(key, HIDE_SUBSCRIPTIONS_SETTING_ID)
            constInt(flag, 1)
            invokeStatic(methodReference(SETTINGS_GET_BOOLEAN_OR_DEFAULT), key, flag)
            moveResult(flag, "Z")
            ifEqz(flag, Target.Original)
            constInt(flag, 0)
            fieldsToClear.forEach { field ->
                iput(flag, self, field)
            }
        }
    }
}

@Suppress("unused")
val hideSubscriptionsPatch =
    patch(
        name = "NewX: Hide subscriptions",
        description =
            "Removes creator subscription buttons, counts, tabs, badges, and X Premium/subscription " +
                "upsells and paywalls across NewX.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(featureFlagPatch)

        newXToggle(
            id = HIDE_SUBSCRIPTIONS_SETTING_ID,
            category = Categories.CONTENT,
            strings = settingStrings("piko_newx_hide_subscriptions"),
            order = 205,
            defaultValue = true,
            rebootApp = true,
        )

        execute {
            // 1. Disable subscription, paywall, ComPlat, and upsell feature switches.
            SUBSCRIPTION_FEATURE_FLAGS_DISABLED.forEach { flagName ->
                setNewXFeatureFlag(flagName, enabled = false)
            }

            // 2. Clear creator-subscription eligibility/status flags on Friendship so profile
            //    Subscribe pills, circular Subscribe icons, post/user-list Subscribe CTAs,
            //    Subscriptions tabs, and SuperFollower badges are not rendered.
            val friendshipMatch =
                requireExactlyOne(
                    "NewX Friendship model toString",
                    FriendshipToStringFingerprint.scopedMatchAllOrNull().orEmpty(),
                )
            val friendshipFields =
                friendshipMatch.originalMethod.resolveFieldsByToStringLabels(
                    labels =
                        listOf(
                            FRIENDSHIP_SUPER_FOLLOWING_ME,
                            FRIENDSHIP_SUPER_FOLLOWED_BY_ME,
                            FRIENDSHIP_SUPER_FOLLOW_ELIGIBLE,
                            FRIENDSHIP_PRIVATELY_SUPER_FOLLOWING,
                        ),
                    classByType = ::classDefByOrNull,
                )
            val superFollowFields =
                listOf(
                    FRIENDSHIP_SUPER_FOLLOWING_ME,
                    FRIENDSHIP_SUPER_FOLLOWED_BY_ME,
                    FRIENDSHIP_SUPER_FOLLOW_ELIGIBLE,
                    FRIENDSHIP_PRIVATELY_SUPER_FOLLOWING,
                ).map { label ->
                    friendshipFields.getValue(label).also { field ->
                        if (field.type != "Z") {
                            throw PatchException("NewX Friendship field for '$label' is not boolean: $field")
                        }
                    }
                }
            val friendshipClass = mutableClassDefBy(friendshipMatch.originalClassDef.type)
            clearFieldsInModelConstructors(friendshipClass, "NewX Friendship", superFollowFields)

            // 3. Clear superFollowers and subscriptions counts on RelationshipCounts so profile
            //    stats rows hide "X Subscriptions" and "X Subscribers".
            val countsMatch =
                requireExactlyOne(
                    "NewX RelationshipCounts model toString",
                    RelationshipCountsToStringFingerprint.scopedMatchAllOrNull().orEmpty(),
                )
            val countsFields =
                countsMatch.originalMethod.resolveFieldsByToStringLabels(
                    labels =
                        listOf(
                            RELATIONSHIP_COUNTS_SUPER_FOLLOWERS,
                            RELATIONSHIP_COUNTS_SUBSCRIPTIONS,
                        ),
                    classByType = ::classDefByOrNull,
                )
            val subscriptionCountFields =
                listOf(
                    RELATIONSHIP_COUNTS_SUPER_FOLLOWERS,
                    RELATIONSHIP_COUNTS_SUBSCRIPTIONS,
                ).map { label ->
                    countsFields.getValue(label).also { field ->
                        if (field.type != LONG_BOXED_DESCRIPTOR) {
                            throw PatchException(
                                "NewX RelationshipCounts field for '$label' is not Long?: $field",
                            )
                        }
                    }
                }
            val countsClass = mutableClassDefBy(countsMatch.originalClassDef.type)
            clearFieldsInModelConstructors(countsClass, "NewX RelationshipCounts", subscriptionCountFields)

            // 4. Clear canReceiveGift and isActiveCreator on ProfileUser so cached profiles also
            //    suppress the Subscriptions profile tab and Gift Premium actions.
            val profileUserMatch =
                requireExactlyOne(
                    "NewX ProfileUser model toString",
                    ProfileUserToStringFingerprint.scopedMatchAllOrNull().orEmpty(),
                )
            val canReceiveGiftField =
                profileUserMatch.originalMethod.resolveFieldsByToStringLabels(
                    labels = listOf(PROFILE_USER_CAN_RECEIVE_GIFT),
                    classByType = ::classDefByOrNull,
                ).getValue(PROFILE_USER_CAN_RECEIVE_GIFT).also { field ->
                    if (field.type != "Z") {
                        throw PatchException("NewX ProfileUser canReceiveGift field is not boolean: $field")
                    }
                }
            val superFollowEligibleField = friendshipFields.getValue(FRIENDSHIP_SUPER_FOLLOW_ELIGIBLE)
            val isActiveCreatorField =
                resolveProfileUserActiveCreatorField(
                    profileUserClass = profileUserMatch.originalClassDef,
                    superFollowEligibleField = superFollowEligibleField,
                )
            val profileUserClass = mutableClassDefBy(profileUserMatch.originalClassDef.type)
            clearFieldsInModelConstructors(
                profileUserClass,
                "NewX ProfileUser",
                listOf(canReceiveGiftField, isActiveCreatorField),
            )
        }
    }
