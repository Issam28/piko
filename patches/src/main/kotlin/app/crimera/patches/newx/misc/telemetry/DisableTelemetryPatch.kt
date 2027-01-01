/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.telemetry

import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.parameterDescriptors
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.misc.extension.newXInitHook
import app.crimera.patches.newx.misc.featureflags.featureFlagPatch
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.EXTENSION_PACKAGE
import app.crimera.patches.newx.utils.setNewXFeatureFlag
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefByStrings
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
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
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val BOOLEAN_DESCRIPTOR = "Z"
private const val VOID_DESCRIPTOR = "V"
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val EXCEPTION_DESCRIPTOR = "Ljava/lang/Exception;"
private const val THROWABLE_DESCRIPTOR = "Ljava/lang/Throwable;"
private const val CONTINUATION_DESCRIPTOR = "Lkotlin/coroutines/Continuation;"
private const val SUSPEND_LAMBDA_DESCRIPTOR = "Lkotlin/coroutines/jvm/internal/SuspendLambda;"
private const val KOTLIN_UNIT_DESCRIPTOR = "Lkotlin/Unit;"
private const val NON_FATAL_ERROR_DESCRIPTOR = "Lcom/x/logger/NonFatalError;"

private const val SCRIBING_SCOPE = "Lcom/x/scribing/"
private const val SCRIBING_WORKMANAGER_SCOPE = "Lcom/x/scribing/workmanager/"
private const val SCRIBING_NETWORK_SCOPE = "Lcom/x/scribing/network/"
private const val CES_SCOPE = "Lcom/x/ces/"
private const val PERFTOWN_SCOPE = "Lcom/x/perftown/"
private const val ANDROID_UTILS_SCOPE = "Lcom/x/android/utils/"
private const val WORK_PACKAGE_PREFIX = "Landroidx/work/"
private const val CRASHLYTICS_SCOPE = "Lcom/google/firebase/crashlytics/"
private const val CRASHLYTICS_COMMON_PREFIX = "Lcom/google/firebase/crashlytics/internal/common/"
private const val FIREBASE_SESSIONS_SETTINGS_SCOPE = "Lcom/google/firebase/sessions/settings/"
private const val APP_MEASUREMENT_SCOPE = "Lcom/google/android/gms/measurement/internal/"
private const val DATATRANSPORT_RUNTIME_SCOPE = "Lcom/google/android/datatransport/runtime/"

private const val SCRIBES_WORKER_DESCRIPTOR = "Lcom/x/scribing/workmanager/ScribesWorker;"
private const val INSTALLED_APPS_WORKER_DESCRIPTOR = "Lcom/x/promoted/InstalledAppsWorker;"
private const val DATATRANSPORT_JOB_SERVICE_DESCRIPTOR =
    "Lcom/google/android/datatransport/runtime/scheduling/jobscheduling/JobInfoSchedulerService;"
private const val JOB_PARAMETERS_DESCRIPTOR = "Landroid/app/job/JobParameters;"

private const val TELEMETRY_BLOCKER_DESCRIPTOR = "$EXTENSION_PACKAGE/misc/TelemetryBlocker;"
private val TELEMETRY_BLOCKER_IS_ENABLED =
    methodReference("$TELEMETRY_BLOCKER_DESCRIPTOR->isEnabled()$BOOLEAN_DESCRIPTOR")
private val TELEMETRY_BLOCKER_MARK_CONTEXT_READY =
    methodReference("$TELEMETRY_BLOCKER_DESCRIPTOR->markContextReady()$VOID_DESCRIPTOR")

private const val USER_EVENT_REPORTER_TAG = "UserEventReporterImpl"
private const val EMPTY_EVENT_NAME_MSG = "Skipping event with empty event name"
private val FLUSH_TRIGGERS_TAGS = setOf("ScribeEventsFlushTriggersImpl", "ScribeEventsFlushTriggers")
private const val PERIODIC_FLUSH_MSG = "Starting periodic flush jobs: memoryToDb="
private const val SCRIBES_SAFETY_NET_INTERVAL_FLAG = "xlite_scribe_safety_net_flush_interval_seconds"
private const val SCRIBES_WORKER_PREFIX = "ScribesWorker-"
private const val SCRIBES_ONE_TIME_SUFFIX = "-oneTime"
private const val NET_OP_REPORTER_TAG = "ClientNetworkOperationReporter"
private const val NET_OP_MSG = "Scribing client network operation: type="
private const val NET_REQ_REPORTER_TAG = "ClientNetworkRequestReporter"
private const val NET_REQ_MSG = "Scribing client network request: type="
private const val DEFAULT_CES_REPO_TAG = "DefaultCesRepository"
private const val PERFTOWN_HIGH_RATE = "perftown_high_priority_sampling_rate"
private const val PERFTOWN_LOW_RATE = "perftown_low_priority_sampling_rate"
private const val CRASHLYTICS_MANIFEST_FLAG_MSG = "firebase_crashlytics_collection_enabled manifest flag"
private const val CRASHLYTICS_AUTO_COLLECTION_MSG = "Crashlytics automatic data collection "
private const val CRASHLYTICS_LOGGER_ID = "crashlytics-logger"
private const val OOME_NON_FATAL_MSG = "oome_non_fatal"
private const val SESSIONS_CACHE_MSG = "Remote settings cache not expired. Using cached values."
private const val SESSIONS_INSTALL_ID_HEADER = "X-Crashlytics-Installation-ID"
private const val ANALYTICS_DEACTIVATED_KEY = "firebase_analytics_collection_deactivated"
private const val DATATRANSPORT_JOB_SCHEDULER_TAG = "TRuntime.JobInfoScheduler"
private const val DATATRANSPORT_ALREADY_SCHEDULED_MSG = "Upload for context %s is already scheduled. Returning..."
private const val DATATRANSPORT_NULL_TRANSFORMER_MSG = "Null transformer"
private const val DATATRANSPORT_NULL_NAME_MSG = "Null transportName"

private val TELEMETRY_MANIFEST_META_DATA =
    listOf(
        "firebase_crashlytics_collection_enabled" to "false",
        "firebase_analytics_collection_deactivated" to "true",
        "firebase_analytics_collection_enabled" to "false",
        "google_analytics_adid_collection_enabled" to "false",
        "google_analytics_automatic_screen_reporting_enabled" to "false",
        "google_analytics_default_allow_ad_storage" to "false",
        "google_analytics_default_allow_analytics_storage" to "false",
        "google_analytics_default_allow_ad_user_data" to "false",
        "google_analytics_default_allow_ad_personalization_signals" to "false",
        "firebase_performance_collection_deactivated" to "true",
        "firebase_performance_collection_enabled" to "false",
        "firebase_sessions_enabled" to "false",
    )

private val TELEMETRY_FEATURE_FLAGS_DISABLED =
    listOf(
        "video_promoted_logging_content_log_enabled",
        "x_lite_infra_client_network_request_enabled",
        "x_lite_infra_session_energy_telemetry_enabled",
        "x_lite_infra_session_frame_health_telemetry_enabled",
        "x_android_infra_process_exit_telemetry_enabled",
        "subscriptions_braze_enabled",
        "x_lite_notifications_push_drop_reasons_scribe_enabled",
        "x_lite_notifications_push_overwrite_scribe_enabled",
        "x_lite_notifications_push_seen_scribe_enabled",
        "x_lite_notifications_push_big_picture_failure_scribe_enabled",
        "x_lite_notifications_push_xchat_dismiss_scribe_enabled",
        "x_lite_notifications_logged_out_permission_arm_scribe_enabled",
        "av_chat_android_dev_logs_to_analytics_enabled",
    )

private object UserEventReporterSubmitFingerprint : Fingerprint(
    definingClass = SCRIBING_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(EMPTY_EVENT_NAME_MSG)),
    custom = { method, _ -> methodContainsExactString(method, USER_EVENT_REPORTER_TAG) },
)

private object ScribeFlushTriggersStartFingerprint : Fingerprint(
    definingClass = SCRIBING_SCOPE,
    returnType = VOID_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string(PERIODIC_FLUSH_MSG)),
    custom = { method, _ -> FLUSH_TRIGGERS_TAGS.any { tag -> methodContainsExactString(method, tag) } },
)

private object ScribesWorkerPeriodicSchedulerFingerprint : Fingerprint(
    definingClass = SCRIBING_WORKMANAGER_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(SCRIBES_SAFETY_NET_INTERVAL_FLAG)),
    custom = { method, _ -> methodContainsExactString(method, SCRIBES_WORKER_PREFIX) },
)

private object ClientNetworkOperationReporterFingerprint : Fingerprint(
    definingClass = SCRIBING_NETWORK_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(NET_OP_MSG)),
    custom = { method, _ -> methodContainsExactString(method, NET_OP_REPORTER_TAG) },
)

private object ClientNetworkRequestReporterFingerprint : Fingerprint(
    definingClass = SCRIBING_NETWORK_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(NET_REQ_MSG)),
    custom = { method, _ -> methodContainsExactString(method, NET_REQ_REPORTER_TAG) },
)

private object DefaultCesRepositoryFingerprint : Fingerprint(
    definingClass = CES_SCOPE,
    filters = listOf(string(DEFAULT_CES_REPO_TAG)),
)

private object PerftownSamplerFingerprint : Fingerprint(
    definingClass = PERFTOWN_SCOPE,
    returnType = BOOLEAN_DESCRIPTOR,
    filters = listOf(string(PERFTOWN_HIGH_RATE)),
    custom = { method, _ -> methodContainsExactString(method, PERFTOWN_LOW_RATE) },
)

private object CrashlyticsLoggerIdFingerprint : Fingerprint(
    definingClass = ANDROID_UTILS_SCOPE,
    returnType = STRING_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string(CRASHLYTICS_LOGGER_ID)),
)

private object FirebaseCrashlyticsFacadeFingerprint : Fingerprint(
    definingClass = CRASHLYTICS_SCOPE,
    returnType = VOID_DESCRIPTOR,
    parameters = listOf(STRING_DESCRIPTOR, STRING_DESCRIPTOR),
    custom = { method, classDef ->
        isDirectPackageMember(classDef.type, CRASHLYTICS_SCOPE) &&
            !AccessFlags.STATIC.isSet(method.accessFlags) &&
            classDef.instanceFields.any { field -> field.type.startsWith(CRASHLYTICS_COMMON_PREFIX) }
    },
)

private object FirebaseSessionsRemoteSettingsFingerprint : Fingerprint(
    definingClass = FIREBASE_SESSIONS_SETTINGS_SCOPE,
    returnType = OBJECT_DESCRIPTOR,
    parameters = listOf(CONTINUATION_DESCRIPTOR),
    filters = listOf(string(SESSIONS_CACHE_MSG)),
    custom = { method, _ -> methodContainsExactString(method, SESSIONS_INSTALL_ID_HEADER) },
)

private object AppMeasurementDeactivatedFingerprint : Fingerprint(
    definingClass = APP_MEASUREMENT_SCOPE,
    returnType = BOOLEAN_DESCRIPTOR,
    parameters = emptyList(),
    filters = listOf(string(ANALYTICS_DEACTIVATED_KEY)),
)

private object DataTransportSendFingerprint : Fingerprint(
    definingClass = DATATRANSPORT_RUNTIME_SCOPE,
    returnType = VOID_DESCRIPTOR,
    filters = listOf(string(DATATRANSPORT_NULL_TRANSFORMER_MSG)),
    custom = { method, _ ->
        !AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.parameterTypes.size == 2 &&
            methodContainsExactString(method, DATATRANSPORT_NULL_NAME_MSG)
    },
)

internal data class ResolvedUserEventReporterTargets(
    val ownerDescriptor: String,
    val submitEventMethod: Method,
    val structuredEventMethod: Method,
    val flushTriggerMethod: Method,
    val enqueueWorkerMethod: Method,
)

internal data class ResolvedCrashlyticsLoggerTargets(
    val ownerDescriptor: String,
    val breadcrumbMethod: Method,
    val nonFatalMethod: Method,
)

internal data class ResolvedFirebaseCrashlyticsFacadeTargets(
    val ownerDescriptor: String,
    val recordExceptionMethod: Method,
    val setCustomKeyMethod: Method,
)

private val newXDisableTelemetryResourcePatch =
    patch(
        description = "Disables Firebase Analytics, Crashlytics, Performance, and Sessions collection in AndroidManifest.xml.",
    ) {
        finalize {
            resourceXml("AndroidManifest.xml").use { manifest ->
                val application =
                    requireExactlyOne(
                        "AndroidManifest application element",
                        manifest.elements("application").toList(),
                    )
                val existingMetaData =
                    application.elements("meta-data").associateBy { element ->
                        element.attribute("android:name")
                    }
                TELEMETRY_MANIFEST_META_DATA.forEach { (name, value) ->
                    val existing = existingMetaData[name]
                    if (existing != null) {
                        existing.setAttribute("android:value", value)
                    } else {
                        application.appendChild("meta-data") {
                            setAttribute("android:name", name)
                            setAttribute("android:value", value)
                        }
                    }
                }
            }
        }
    }

@Suppress("unused")
val newXDisableTelemetryPatch =
    patch(
        name = "NewX: Disable analytics and telemetry",
        description =
            "Disables X scribing, network telemetry, installed-app reporting, Perftown sampling, " +
                "Braze, Firebase Analytics, Crashlytics, Performance, and Sessions without breaking app functionality.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch, featureFlagPatch, newXDisableTelemetryResourcePatch)

        newXToggle(
            id = "newx.advanced.disable_analytics",
            category = Categories.ADVANCED,
            strings = settingStrings("piko_newx_disable_analytics"),
            order = 50,
            defaultValue = true,
            rebootApp = true,
        )

        execute {
            // sharedExtensionPatch finalizes after this patch and inserts Utils.setContext at index 0,
            // so markContextReady() always runs right after shared context initialization.
            newXInitHook.fingerprint.method.insertHook(
                index = 0,
                relocateBranchTargets = false,
            ) {
                invokeStatic(TELEMETRY_BLOCKER_MARK_CONTEXT_READY)
            }

            val unitField = resolveKotlinUnitInstanceField(classDefBy(KOTLIN_UNIT_DESCRIPTOR))

            // 1. X primary scribe / client-event pipeline: drop events, stop periodic flush timers,
            // and short-circuit ScribesWorker to Result.success().
            val reporterTargets =
                resolveUserEventReporterTargets(
                    UserEventReporterSubmitFingerprint.scopedMatchAll().map { it.originalClassDef to it.originalMethod },
                )
            val mutableReporterClass = mutableClassDefBy(reporterTargets.ownerDescriptor)
            injectReturnVoidIfTelemetryDisabled(
                mutableReporterClass,
                mutableReporterClass.requireMutableMethod(reporterTargets.submitEventMethod, "UserEventReporter submit"),
            )
            injectReturnVoidIfTelemetryDisabled(
                mutableReporterClass,
                mutableReporterClass.requireMutableMethod(
                    reporterTargets.structuredEventMethod,
                    "UserEventReporter structured event",
                ),
            )
            injectReturnVoidIfTelemetryDisabled(
                mutableReporterClass,
                mutableReporterClass.requireMutableMethod(
                    reporterTargets.flushTriggerMethod,
                    "UserEventReporter flush trigger",
                ),
            )
            injectReturnVoidIfTelemetryDisabled(
                mutableReporterClass,
                mutableReporterClass.requireMutableMethod(
                    reporterTargets.enqueueWorkerMethod,
                    "UserEventReporter ScribesWorker enqueue",
                ),
            )

            val flushTriggersMatch =
                requireExactlyOne(
                    "NewX ScribeEventsFlushTriggersImpl periodic starter",
                    ScribeFlushTriggersStartFingerprint.scopedMatchAll(),
                )
            injectReturnVoidIfTelemetryDisabled(flushTriggersMatch.classDef, flushTriggersMatch.method)

            val scribesPeriodicSchedulerMatch =
                requireExactlyOne(
                    "NewX ScribesWorker periodic safety-net scheduler",
                    ScribesWorkerPeriodicSchedulerFingerprint.scopedMatchAll(),
                )
            injectReturnVoidIfTelemetryDisabled(
                scribesPeriodicSchedulerMatch.classDef,
                scribesPeriodicSchedulerMatch.method,
            )

            val scribesWorkerClass = mutableClassDefBy(SCRIBES_WORKER_DESCRIPTOR)
            val scribesDoWork = resolveWorkerDoWorkMethod(scribesWorkerClass, "ScribesWorker")
            val workResultSuccess = resolveWorkResultSuccessMethod(scribesDoWork)
            injectReturnStaticMethodResultIfTelemetryDisabled(
                scribesWorkerClass,
                scribesDoWork,
                workResultSuccess,
            )

            // 2. X installed-app inventory worker: stop PackageManager app scanning and GraphQL upload.
            val installedAppsWorkerClass = mutableClassDefBy(INSTALLED_APPS_WORKER_DESCRIPTOR)
            val installedAppsDoWork = resolveWorkerDoWorkMethod(installedAppsWorkerClass, "InstalledAppsWorker")
            injectReturnStaticMethodResultIfTelemetryDisabled(
                installedAppsWorkerClass,
                installedAppsDoWork,
                workResultSuccess,
            )

            // 3. X CES network telemetry: drop network operation/request reports and exit the 60s upload loop.
            val netOpMatch =
                requireExactlyOne(
                    "NewX ClientNetworkOperationReporter report method",
                    ClientNetworkOperationReporterFingerprint.scopedMatchAll(),
                )
            injectReturnVoidIfTelemetryDisabled(netOpMatch.classDef, netOpMatch.method)

            val netReqMatch =
                requireExactlyOne(
                    "NewX ClientNetworkRequestReporter report method",
                    ClientNetworkRequestReporterFingerprint.scopedMatchAll(),
                )
            injectReturnVoidIfTelemetryDisabled(netReqMatch.classDef, netReqMatch.method)

            val cesRepoClass =
                requireExactlyOne(
                    "NewX DefaultCesRepository class",
                    DefaultCesRepositoryFingerprint.scopedMatchAll().map { it.originalClassDef }.distinctBy { it.type },
                ) { it.type }
            val cesLoopType = resolveCesUploadLoopType(cesRepoClass, ::classDefByOrNull)
            val mutableCesLoopClass = mutableClassDefBy(cesLoopType)
            val cesLoopInvokeSuspend = resolveInvokeSuspendMethod(mutableCesLoopClass, "CES upload loop")
            injectReturnStaticFieldIfTelemetryDisabled(mutableCesLoopClass, cesLoopInvokeSuspend, unitField)

            // 4. X Perftown Choreographer frame-drop sampler: disable sampling so frame callbacks aren't attached.
            val perftownMatch =
                requireExactlyOne(
                    "NewX Perftown sampler",
                    PerftownSamplerFingerprint.scopedMatchAll(),
                )
            injectReturnBooleanIfTelemetryDisabled(perftownMatch.classDef, perftownMatch.method, value = false)

            // 5. Firebase Crashlytics: override automatic collection gate (supersedes X's runtime
            // SharedPreferences force-enable), drop custom keys/non-fatals/breadcrumbs.
            val (arbiterClassDef, arbiterCheckMethod) =
                resolveDataCollectionArbiterCheck(classDefByStrings(CRASHLYTICS_MANIFEST_FLAG_MSG))
            val mutableArbiterClass = mutableClassDefBy(arbiterClassDef.type)
            injectReturnBooleanIfTelemetryDisabled(
                mutableArbiterClass,
                mutableArbiterClass.requireMutableMethod(arbiterCheckMethod, "Crashlytics DataCollectionArbiter"),
                value = false,
            )

            val crashlyticsFacade =
                resolveFirebaseCrashlyticsFacadeTargets(
                    FirebaseCrashlyticsFacadeFingerprint.scopedMatchAll().map { it.originalClassDef to it.originalMethod },
                )
            val mutableFacadeClass = mutableClassDefBy(crashlyticsFacade.ownerDescriptor)
            injectReturnVoidIfTelemetryDisabled(
                mutableFacadeClass,
                mutableFacadeClass.requireMutableMethod(
                    crashlyticsFacade.recordExceptionMethod,
                    "FirebaseCrashlytics recordException",
                ),
            )
            injectReturnVoidIfTelemetryDisabled(
                mutableFacadeClass,
                mutableFacadeClass.requireMutableMethod(
                    crashlyticsFacade.setCustomKeyMethod,
                    "FirebaseCrashlytics setCustomKey",
                ),
            )

            val crashlyticsLogger =
                resolveCrashlyticsLoggerTargets(
                    CrashlyticsLoggerIdFingerprint.scopedMatchAll().map { it.originalClassDef },
                )
            val mutableLoggerClass = mutableClassDefBy(crashlyticsLogger.ownerDescriptor)
            injectReturnVoidIfTelemetryDisabled(
                mutableLoggerClass,
                mutableLoggerClass.requireMutableMethod(
                    crashlyticsLogger.breadcrumbMethod,
                    "NewX CrashlyticsLogger breadcrumb",
                ),
            )
            injectReturnVoidIfTelemetryDisabled(
                mutableLoggerClass,
                mutableLoggerClass.requireMutableMethod(
                    crashlyticsLogger.nonFatalMethod,
                    "NewX CrashlyticsLogger non-fatal",
                ),
            )

            // 6. Firebase Sessions remote settings: skip startup HTTP fetch to firebase-settings.crashlytics.com.
            val sessionsRemoteMatch =
                requireExactlyOne(
                    "Firebase Sessions RemoteSettings updateSettings",
                    FirebaseSessionsRemoteSettingsFingerprint.scopedMatchAll(),
                )
            injectReturnStaticFieldIfTelemetryDisabled(
                sessionsRemoteMatch.classDef,
                sessionsRemoteMatch.method,
                unitField,
            )

            // 7. Google App Measurement / Firebase Analytics: report collection as permanently deactivated.
            val appMeasMatch =
                requireExactlyOne(
                    "AppMeasurement firebase_analytics_collection_deactivated check",
                    AppMeasurementDeactivatedFingerprint.scopedMatchAll(),
                )
            injectReturnBooleanIfTelemetryDisabled(appMeasMatch.classDef, appMeasMatch.method, value = true)

            // 8. Google DataTransport / Firelog uploader (Crashlytics, Sessions, Perf, MLKit, Play Billing,
            // FCM metrics): drop new events cleanly while invoking TransportScheduleCallback, stop new
            // JobInfoScheduler jobs, and immediately complete any pre-existing JobInfoSchedulerService jobs.
            val dataTransportJobService = mutableClassDefBy(DATATRANSPORT_JOB_SERVICE_DESCRIPTOR)
            val dataTransportOnStartJob = resolveJobServiceOnStartJobMethod(dataTransportJobService)
            injectReturnBooleanIfTelemetryDisabled(dataTransportJobService, dataTransportOnStartJob, value = false)

            val (dtSchedulerClassDef, dtScheduleMethod) =
                resolveDataTransportJobSchedulerMethod(classDefByStrings(DATATRANSPORT_JOB_SCHEDULER_TAG))
            val mutableDtSchedulerClass = mutableClassDefBy(dtSchedulerClassDef.type)
            injectReturnVoidIfTelemetryDisabled(
                mutableDtSchedulerClass,
                mutableDtSchedulerClass.requireMutableMethod(dtScheduleMethod, "DataTransport JobInfoScheduler"),
            )

            val dtSendMatch =
                requireExactlyOne(
                    "DataTransport TransportImpl schedule method",
                    DataTransportSendFingerprint.scopedMatchAll(),
                )
            val callbackType = dtSendMatch.originalMethod.parameterTypes[1].toString()
            val callbackMethod = resolveTransportScheduleCallbackMethod(classDefBy(callbackType))
            injectCompleteTransportScheduleIfTelemetryDisabled(
                dtSendMatch.classDef,
                dtSendMatch.method,
                callbackMethod,
            )

            // 9. Disable built-in X telemetry, promoted logging, energy/frame-health/process-exit,
            // push-scribe, and Braze feature switches (preserving user overrides in Feature Switches).
            TELEMETRY_FEATURE_FLAGS_DISABLED.forEach { flagName ->
                setNewXFeatureFlag(flagName, enabled = false)
            }
        }
    }

internal fun resolveKotlinUnitInstanceField(unitClass: ClassDef): FieldReference =
    requireExactlyOne(
        "Kotlin Unit static singleton field",
        unitClass.staticFields.filter { field -> field.type == KOTLIN_UNIT_DESCRIPTOR },
    ) { field -> field.toString() }

internal fun resolveUserEventReporterTargets(
    submitCandidates: Iterable<Pair<ClassDef, Method>>,
): ResolvedUserEventReporterTargets {
    val (ownerClass, submitMethod) =
        requireExactlyOne(
            "NewX UserEventReporterImpl submit method",
            submitCandidates.filter { (_, method) ->
                method.returnType == VOID_DESCRIPTOR &&
                    method.implementation != null &&
                    methodContainsExactString(method, USER_EVENT_REPORTER_TAG) &&
                    methodContainsExactString(method, EMPTY_EVENT_NAME_MSG)
            },
        ) { (_, method) -> method.toString() }

    val structuredMethod =
        requireExactlyOne(
            "NewX UserEventReporterImpl structured event method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                candidate.name != "<init>" &&
                    candidate.name != submitMethod.name &&
                    candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterTypes.size >= 8 &&
                    methodCallsExactMethod(candidate, ownerClass.type, submitMethod.name)
            },
        )

    val flushTriggerMethod =
        requireExactlyOne(
            "NewX UserEventReporterImpl flush trigger method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                candidate.name != "<init>" &&
                    candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterTypes.size == 1 &&
                    candidate.parameterTypes[0].toString().startsWith(SCRIBING_SCOPE)
            },
        )

    val enqueueWorkerMethod =
        requireExactlyOne(
            "NewX UserEventReporterImpl ScribesWorker enqueue method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                candidate.name != "<init>" &&
                    candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterDescriptors() == listOf(BOOLEAN_DESCRIPTOR) &&
                    methodContainsExactString(candidate, SCRIBES_WORKER_PREFIX) &&
                    methodContainsExactString(candidate, SCRIBES_ONE_TIME_SUFFIX)
            },
        )

    return ResolvedUserEventReporterTargets(
        ownerDescriptor = ownerClass.type,
        submitEventMethod = submitMethod,
        structuredEventMethod = structuredMethod,
        flushTriggerMethod = flushTriggerMethod,
        enqueueWorkerMethod = enqueueWorkerMethod,
    )
}

internal fun resolveWorkResultSuccessMethod(doWorkMethod: Method): MethodReference {
    val instructions =
        doWorkMethod.implementation?.instructions
            ?: throw PatchException("Worker doWork method has no implementation: $doWorkMethod")
    val candidates =
        instructions
            .filter { instruction -> instruction.opcode == Opcode.INVOKE_STATIC }
            .mapNotNull { instruction -> instruction.getReference<MethodReference>() }
            .filter { methodRef ->
                methodRef.definingClass.startsWith(WORK_PACKAGE_PREFIX) &&
                    methodRef.parameterTypes.isEmpty() &&
                    methodRef.returnType.startsWith(WORK_PACKAGE_PREFIX)
            }
            .distinctBy { it.toString() }

    return requireExactlyOne(
        "WorkManager ListenableWorker.Result.success() in $doWorkMethod",
        candidates,
    ) { ref -> ref.toString() }
}

internal fun resolveCesUploadLoopType(
    cesRepoClass: ClassDef,
    classByType: (String) -> ClassDef?,
): String {
    val instantiatedLoopTypes =
        cesRepoClass.methods
            .filter { it.name == "<init>" }
            .flatMap { constructor ->
                constructor.implementation?.instructions?.toList().orEmpty()
                    .filter { it.opcode == Opcode.NEW_INSTANCE }
                    .mapNotNull { it.getReference<TypeReference>()?.type }
            }
            .filter { type ->
                type.startsWith(CES_SCOPE) && classByType(type)?.superclass == SUSPEND_LAMBDA_DESCRIPTOR
            }
            .distinct()

    return requireExactlyOne("NewX CES periodic upload loop SuspendLambda", instantiatedLoopTypes)
}

internal fun resolveDataCollectionArbiterCheck(
    candidateClasses: Iterable<ClassDef>,
): Pair<ClassDef, Method> {
    val matches =
        candidateClasses
            .distinctBy { it.type }
            .flatMap { classDef ->
                val logMethods =
                    classDef.methods.filter { method ->
                        methodContainsExactString(method, CRASHLYTICS_MANIFEST_FLAG_MSG) &&
                            methodContainsExactString(method, CRASHLYTICS_AUTO_COLLECTION_MSG)
                    }
                logMethods.flatMap { logMethod ->
                    classDef.methods
                        .filter { candidate ->
                            candidate.returnType == BOOLEAN_DESCRIPTOR &&
                                candidate.parameterTypes.isEmpty() &&
                                !AccessFlags.STATIC.isSet(candidate.accessFlags) &&
                                methodCallsExactMethod(candidate, classDef.type, logMethod.name)
                        }
                        .map { candidate -> classDef to candidate }
                }
            }

    return requireExactlyOne(
        "Firebase Crashlytics DataCollectionArbiter.isAutomaticDataCollectionEnabled",
        matches,
    ) { (_, method) -> method.toString() }
}

internal fun resolveFirebaseCrashlyticsFacadeTargets(
    keySetterCandidates: Iterable<Pair<ClassDef, Method>>,
): ResolvedFirebaseCrashlyticsFacadeTargets {
    val (ownerClass, setCustomKeyMethod) =
        requireExactlyOne(
            "FirebaseCrashlytics setCustomKey method",
            keySetterCandidates.filter { (classDef, method) ->
                isDirectPackageMember(classDef.type, CRASHLYTICS_SCOPE) &&
                    !AccessFlags.STATIC.isSet(method.accessFlags) &&
                    method.returnType == VOID_DESCRIPTOR &&
                    method.parameterDescriptors() == listOf(STRING_DESCRIPTOR, STRING_DESCRIPTOR) &&
                    classDef.instanceFields.any { field -> field.type.startsWith(CRASHLYTICS_COMMON_PREFIX) }
            },
        ) { (_, method) -> method.toString() }

    val recordExceptionMethod =
        requireExactlyOne(
            "FirebaseCrashlytics recordException method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                !AccessFlags.STATIC.isSet(candidate.accessFlags) &&
                    candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterTypes.size == 2 &&
                    candidate.parameterTypes[0].toString() == THROWABLE_DESCRIPTOR
            },
        )

    return ResolvedFirebaseCrashlyticsFacadeTargets(
        ownerDescriptor = ownerClass.type,
        recordExceptionMethod = recordExceptionMethod,
        setCustomKeyMethod = setCustomKeyMethod,
    )
}

internal fun resolveCrashlyticsLoggerTargets(
    candidateClasses: Iterable<ClassDef>,
): ResolvedCrashlyticsLoggerTargets {
    val ownerClass =
        requireExactlyOne(
            "NewX CrashlyticsLogger class in $ANDROID_UTILS_SCOPE",
            candidateClasses
                .distinctBy { it.type }
                .filter { classDef ->
                    isDirectPackageMember(classDef.type, ANDROID_UTILS_SCOPE) &&
                        classDef.methods.any { method ->
                            method.returnType == STRING_DESCRIPTOR &&
                                method.parameterTypes.isEmpty() &&
                                methodContainsExactString(method, CRASHLYTICS_LOGGER_ID)
                        }
                },
        ) { it.type }

    val breadcrumbMethod =
        requireExactlyOne(
            "NewX CrashlyticsLogger breadcrumb method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterDescriptors() == listOf(STRING_DESCRIPTOR, STRING_DESCRIPTOR)
            },
        )

    val nonFatalMethod =
        requireExactlyOne(
            "NewX CrashlyticsLogger non-fatal method in ${ownerClass.type}",
            ownerClass.methods.filter { candidate ->
                candidate.returnType == VOID_DESCRIPTOR &&
                    candidate.parameterDescriptors() ==
                        listOf(STRING_DESCRIPTOR, NON_FATAL_ERROR_DESCRIPTOR, STRING_DESCRIPTOR) &&
                    methodContainsExactString(candidate, OOME_NON_FATAL_MSG)
            },
        )

    return ResolvedCrashlyticsLoggerTargets(
        ownerDescriptor = ownerClass.type,
        breadcrumbMethod = breadcrumbMethod,
        nonFatalMethod = nonFatalMethod,
    )
}

internal fun resolveDataTransportJobSchedulerMethod(
    candidateClasses: Iterable<ClassDef>,
): Pair<ClassDef, Method> {
    val matches =
        candidateClasses
            .distinctBy { it.type }
            .flatMap { classDef ->
                classDef.methods
                    .filter { method ->
                        !AccessFlags.STATIC.isSet(method.accessFlags) &&
                            method.returnType == VOID_DESCRIPTOR &&
                            method.parameterTypes.size == 3 &&
                            method.parameterTypes[1].toString() == "I" &&
                            method.parameterTypes[2].toString() == BOOLEAN_DESCRIPTOR &&
                            methodContainsExactString(method, DATATRANSPORT_JOB_SCHEDULER_TAG) &&
                            methodContainsExactString(method, DATATRANSPORT_ALREADY_SCHEDULED_MSG)
                    }
                    .map { method -> classDef to method }
            }

    return requireExactlyOne(
        "Google DataTransport JobInfoScheduler.schedule",
        matches,
    ) { (_, method) -> method.toString() }
}

internal fun resolveTransportScheduleCallbackMethod(callbackInterface: ClassDef): MethodReference =
    requireExactlyOne(
        "Google DataTransport TransportScheduleCallback.onSchedule in ${callbackInterface.type}",
        callbackInterface.methods.filter { method ->
            !AccessFlags.STATIC.isSet(method.accessFlags) &&
                method.returnType == VOID_DESCRIPTOR &&
                method.parameterDescriptors() == listOf(EXCEPTION_DESCRIPTOR)
        },
    ) { method -> method.toString() }

internal fun injectCompleteTransportScheduleIfTelemetryDisabled(
    ownerClass: MutableClass,
    method: MutableMethod,
    callbackMethod: MethodReference,
): MutableMethod {
    val target = ownerClass.ensureEntryScratchRegisters(method, 2)
    val callbackParamRegister = target.p0Register + 2
    target.insertHook(index = 0, relocateBranchTargets = false) {
        val flagReg = scratchRegister(RegisterLimit.FOUR_BIT)
        val callbackReg = scratchRegister(RegisterLimit.FOUR_BIT)
        invokeStatic(TELEMETRY_BLOCKER_IS_ENABLED)
        moveResult(flagReg, BOOLEAN_DESCRIPTOR)
        ifEqz(flagReg, Target.Original)
        move(callbackReg, callbackParamRegister, callbackMethod.definingClass)
        ifEqz(callbackReg, Target.Local("skip_callback"))
        constInt(flagReg, 0)
        invokeInterface(callbackMethod, callbackReg, flagReg)
        label("skip_callback")
        returnVoid()
    }
    return target
}

private fun resolveJobServiceOnStartJobMethod(serviceClass: MutableClass): MutableMethod =
    requireExactlyOne(
        "DataTransport JobInfoSchedulerService.onStartJob in ${serviceClass.type}",
        serviceClass.methods.filter { method ->
            method.name == "onStartJob" &&
                method.returnType == BOOLEAN_DESCRIPTOR &&
                method.parameterDescriptors() == listOf(JOB_PARAMETERS_DESCRIPTOR)
        },
    )

internal fun injectReturnVoidIfTelemetryDisabled(
    ownerClass: MutableClass,
    method: MutableMethod,
): MutableMethod {
    val target = ownerClass.ensureEntryScratchRegisters(method, 1)
    target.insertHook(index = 0, relocateBranchTargets = false) {
        val reg = scratchRegister(RegisterLimit.FOUR_BIT)
        invokeStatic(TELEMETRY_BLOCKER_IS_ENABLED)
        moveResult(reg, BOOLEAN_DESCRIPTOR)
        ifEqz(reg, Target.Original)
        returnVoid()
    }
    return target
}

internal fun injectReturnBooleanIfTelemetryDisabled(
    ownerClass: MutableClass,
    method: MutableMethod,
    value: Boolean,
): MutableMethod {
    val target = ownerClass.ensureEntryScratchRegisters(method, 1)
    target.insertHook(index = 0, relocateBranchTargets = false) {
        val reg = scratchRegister(RegisterLimit.FOUR_BIT)
        invokeStatic(TELEMETRY_BLOCKER_IS_ENABLED)
        moveResult(reg, BOOLEAN_DESCRIPTOR)
        ifEqz(reg, Target.Original)
        constInt(reg, if (value) 1 else 0)
        returnValue(reg)
    }
    return target
}

internal fun injectReturnStaticFieldIfTelemetryDisabled(
    ownerClass: MutableClass,
    method: MutableMethod,
    field: FieldReference,
): MutableMethod {
    val target = ownerClass.ensureEntryScratchRegisters(method, 1)
    target.insertHook(index = 0, relocateBranchTargets = false) {
        val reg = scratchRegister(RegisterLimit.FOUR_BIT)
        invokeStatic(TELEMETRY_BLOCKER_IS_ENABLED)
        moveResult(reg, BOOLEAN_DESCRIPTOR)
        ifEqz(reg, Target.Original)
        sget(reg, field)
        returnObject(reg)
    }
    return target
}

internal fun injectReturnStaticMethodResultIfTelemetryDisabled(
    ownerClass: MutableClass,
    method: MutableMethod,
    resultFactory: MethodReference,
): MutableMethod {
    val target = ownerClass.ensureEntryScratchRegisters(method, 1)
    target.insertHook(index = 0, relocateBranchTargets = false) {
        val reg = scratchRegister(RegisterLimit.FOUR_BIT)
        invokeStatic(TELEMETRY_BLOCKER_IS_ENABLED)
        moveResult(reg, BOOLEAN_DESCRIPTOR)
        ifEqz(reg, Target.Original)
        invokeStatic(resultFactory)
        moveResult(reg, resultFactory.returnType)
        returnObject(reg)
    }
    return target
}

private fun resolveWorkerDoWorkMethod(
    workerClass: MutableClass,
    label: String,
): MutableMethod =
    requireExactlyOne(
        "NewX $label doWork method in ${workerClass.type}",
        workerClass.methods.filter { method ->
            method.name == "doWork" &&
                method.returnType == OBJECT_DESCRIPTOR &&
                method.parameterDescriptors() == listOf(CONTINUATION_DESCRIPTOR)
        },
    )

private fun resolveInvokeSuspendMethod(
    lambdaClass: MutableClass,
    label: String,
): MutableMethod =
    requireExactlyOne(
        "NewX $label invokeSuspend method in ${lambdaClass.type}",
        lambdaClass.methods.filter { method ->
            method.name == "invokeSuspend" &&
                method.returnType == OBJECT_DESCRIPTOR &&
                method.parameterDescriptors() == listOf(OBJECT_DESCRIPTOR)
        },
    )

private fun MutableClass.ensureEntryScratchRegisters(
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

private fun MutableClass.requireMutableMethod(
    target: Method,
    label: String,
): MutableMethod =
    requireExactlyOne(
        "$label mutable method in $type for $target",
        methods.filter { candidate ->
            candidate.name == target.name &&
                candidate.returnType == target.returnType &&
                candidate.parameterDescriptors() == target.parameterDescriptors()
        },
    )

private fun isDirectPackageMember(
    typeDescriptor: String,
    packagePrefix: String,
): Boolean =
    typeDescriptor.startsWith(packagePrefix) &&
        !typeDescriptor.removePrefix(packagePrefix).contains('/')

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

private fun methodCallsExactMethod(
    method: Method,
    ownerDescriptor: String,
    methodName: String,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    return instructions.any { instruction ->
        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return@any false
        ref.definingClass == ownerDescriptor && ref.name == methodName
    }
}
