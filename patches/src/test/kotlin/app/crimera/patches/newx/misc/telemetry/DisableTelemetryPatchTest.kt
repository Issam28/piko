package app.crimera.patches.newx.misc.telemetry

import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.smali.toInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MethodImplementationBuilder
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DisableTelemetryPatchTest {
    @Test
    fun `resolves UserEventReporterImpl targets and fails closed when missing`() {
        val owner = "Lcom/x/scribing/Reporter;"
        val submit =
            method(owner, "k", listOf("Lcom/x/thrift/clientapp/gen/LogEvent;", "Z"), "V", 4) {
                add("const-string v0, \"UserEventReporterImpl\"")
                add("const-string v1, \"Skipping event with empty event name\"")
                add("return-void")
            }
        val structured =
            method(owner, "a", List(12) { "Ljava/lang/String;" }, "V", 14) {
                add("invoke-virtual {v0, v1, v2}, $owner->k(Lcom/x/thrift/clientapp/gen/LogEvent;Z)V")
                add("return-void")
            }
        val flushTrigger =
            method(owner, "h", listOf("Lcom/x/scribing/Trigger;"), "V", 2) {
                add("return-void")
            }
        val enqueueWorker =
            method(owner, "l", listOf("Z"), "V", 3) {
                add("const-string v0, \"ScribesWorker-\"")
                add("const-string v1, \"-oneTime\"")
                add("return-void")
            }
        val reporterClass = classDef(owner, methods = listOf(submit, structured, flushTrigger, enqueueWorker))

        val resolved = resolveUserEventReporterTargets(listOf(reporterClass to submit))
        assertEquals(owner, resolved.ownerDescriptor)
        assertEquals("k", resolved.submitEventMethod.name)
        assertEquals("a", resolved.structuredEventMethod.name)
        assertEquals("h", resolved.flushTriggerMethod.name)
        assertEquals("l", resolved.enqueueWorkerMethod.name)

        val missingTrigger = classDef(owner, methods = listOf(submit, structured, enqueueWorker))
        assertFailsWith<PatchException> {
            resolveUserEventReporterTargets(listOf(missingTrigger to submit))
        }

        val missingEnqueue = classDef(owner, methods = listOf(submit, structured, flushTrigger))
        assertFailsWith<PatchException> {
            resolveUserEventReporterTargets(listOf(missingEnqueue to submit))
        }
    }

    @Test
    fun `resolves WorkManager Result success factory and CES upload loop`() {
        val doWork =
            method(
                "Lcom/x/scribing/workmanager/ScribesWorker;",
                "doWork",
                listOf("Lkotlin/coroutines/Continuation;"),
                "Ljava/lang/Object;",
                3,
            ) {
                add("invoke-static {}, Landroidx/work/w;->a()Landroidx/work/v;")
                add("move-result-object v0")
                add("return-object v0")
            }
        assertEquals(
            "Landroidx/work/w;->a()Landroidx/work/v;",
            resolveWorkResultSuccessMethod(doWork).toString(),
        )

        val cesRepo =
            classDef(
                "Lcom/x/ces/h;",
                methods =
                    listOf(
                        method("Lcom/x/ces/h;", "<init>", emptyList(), "V", 2, constructor = true) {
                            add("new-instance v0, Lcom/x/ces/c;")
                            add("new-instance v1, Lcom/x/ces/Helper;")
                            add("return-void")
                        },
                    ),
            )
        val loopClass = classDef("Lcom/x/ces/c;", superclass = "Lkotlin/coroutines/jvm/internal/SuspendLambda;")
        val helperClass = classDef("Lcom/x/ces/Helper;")
        val lookup = mapOf(loopClass.type to loopClass, helperClass.type to helperClass)

        assertEquals("Lcom/x/ces/c;", resolveCesUploadLoopType(cesRepo, lookup::get))
        assertFailsWith<PatchException> {
            resolveCesUploadLoopType(cesRepo) { null }
        }
    }

    @Test
    fun `resolves DataCollectionArbiter inside R8-merged class and Crashlytics facade and logger`() {
        val mergedOwner = "Landroidx/constraintlayout/core/widgets/analyzer/e;"
        val logMethod =
            method(mergedOwner, "g", listOf("Z"), "V", 3) {
                add("const-string v0, \"firebase_crashlytics_collection_enabled manifest flag\"")
                add("const-string v1, \"Crashlytics automatic data collection \"")
                add("return-void")
            }
        val checkMethod =
            method(mergedOwner, "f", emptyList(), "Z", 2) {
                add("const/4 v0, 0x1")
                add("invoke-virtual {v1, v0}, $mergedOwner->g(Z)V")
                add("return v0")
            }
        val unrelatedBool =
            method(mergedOwner, "z", emptyList(), "Z", 2) {
                add("const/4 v0, 0x0")
                add("return v0")
            }
        val mergedClass = classDef(mergedOwner, methods = listOf(logMethod, checkMethod, unrelatedBool))

        val (resolvedOwner, resolvedCheck) = resolveDataCollectionArbiterCheck(listOf(mergedClass))
        assertEquals(mergedOwner, resolvedOwner.type)
        assertEquals("f", resolvedCheck.name)

        val facadeOwner = "Lcom/google/firebase/crashlytics/b;"
        val setKey = method(facadeOwner, "b", listOf("Ljava/lang/String;", "Ljava/lang/String;"), "V", 3) {
            add("return-void")
        }
        val recordEx = method(facadeOwner, "a", listOf("Ljava/lang/Throwable;", "Ljava/lang/Object;"), "V", 3) {
            add("return-void")
        }
        val facadeClass =
            classDef(
                facadeOwner,
                fields = listOf(field(facadeOwner, "a", "Lcom/google/firebase/crashlytics/internal/common/n;")),
                methods = listOf(setKey, recordEx),
            )
        val resolvedFacade = resolveFirebaseCrashlyticsFacadeTargets(listOf(facadeClass to setKey))
        assertEquals("a", resolvedFacade.recordExceptionMethod.name)
        assertEquals("b", resolvedFacade.setCustomKeyMethod.name)

        val loggerOwner = "Lcom/x/android/utils/k2;"
        val idMethod = method(loggerOwner, "a", emptyList(), "Ljava/lang/String;", 2) {
            add("const-string v0, \"crashlytics-logger\"")
            add("return-object v0")
        }
        val breadcrumb = method(loggerOwner, "h", listOf("Ljava/lang/String;", "Ljava/lang/String;"), "V", 3, static = true) {
            add("const-string v0, \"FirebaseCrashlytics component is not present.\"")
            add("return-void")
        }
        val nonFatal =
            method(
                loggerOwner,
                "e",
                listOf("Ljava/lang/String;", "Lcom/x/logger/NonFatalError;", "Ljava/lang/String;"),
                "V",
                4,
            ) {
                add("const-string v0, \"oome_non_fatal\"")
                add("const-string v1, \"FirebaseCrashlytics component is not present.\"")
                add("return-void")
            }
        val loggerClass = classDef(loggerOwner, methods = listOf(idMethod, breadcrumb, nonFatal))
        val resolvedLogger = resolveCrashlyticsLoggerTargets(listOf(loggerClass))
        assertEquals("h", resolvedLogger.breadcrumbMethod.name)
        assertEquals("e", resolvedLogger.nonFatalMethod.name)
    }

    @Test
    fun `entry hooks expand zero-local methods and emit valid early returns`() {
        val unitField = ImmutableFieldReference("Lkotlin/Unit;", "a", "Lkotlin/Unit;")
        val resultSuccess = ImmutableMethodReference("Landroidx/work/w;", "a", emptyList(), "Landroidx/work/v;")

        // 0 local registers (only `this` = p0): must expand registers before inserting hook.
        val zeroLocalVoid =
            method("Lfixture/Target;", "v", emptyList(), "V", 1) {
                add("return-void")
            }
        val zeroLocalBool =
            method("Lfixture/Target;", "b", emptyList(), "Z", 1) {
                add("const/4 v0, 0x1")
                add("return v0")
            }
        val zeroLocalUnit =
            method("Lfixture/Target;", "u", listOf("Ljava/lang/Object;"), "Ljava/lang/Object;", 2) {
                add("return-object v1")
            }
        val zeroLocalWorker =
            method("Lfixture/Target;", "w", listOf("Lkotlin/coroutines/Continuation;"), "Ljava/lang/Object;", 2) {
                add("return-object v1")
            }
        val mutableOwner =
            MutableClass(
                classDef(
                    "Lfixture/Target;",
                    methods = listOf(zeroLocalVoid, zeroLocalBool, zeroLocalUnit, zeroLocalWorker),
                ),
            )

        val patchedVoid = injectReturnVoidIfTelemetryDisabled(mutableOwner, mutableOwner.methods.single { it.name == "v" })
        assertEquals(
            listOf(Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.IF_EQZ, Opcode.RETURN_VOID),
            patchedVoid.instructions.take(4).map { it.opcode },
        )

        val patchedBool =
            injectReturnBooleanIfTelemetryDisabled(mutableOwner, mutableOwner.methods.single { it.name == "b" }, false)
        assertEquals(
            listOf(Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.IF_EQZ, Opcode.CONST_4, Opcode.RETURN),
            patchedBool.instructions.take(5).map { it.opcode },
        )

        val patchedUnit =
            injectReturnStaticFieldIfTelemetryDisabled(mutableOwner, mutableOwner.methods.single { it.name == "u" }, unitField)
        assertEquals(
            listOf(Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.IF_EQZ, Opcode.SGET_OBJECT, Opcode.RETURN_OBJECT),
            patchedUnit.instructions.take(5).map { it.opcode },
        )

        val patchedWorker =
            injectReturnStaticMethodResultIfTelemetryDisabled(
                mutableOwner,
                mutableOwner.methods.single { it.name == "w" },
                resultSuccess,
            )
        assertEquals(
            listOf(
                Opcode.INVOKE_STATIC,
                Opcode.MOVE_RESULT,
                Opcode.IF_EQZ,
                Opcode.INVOKE_STATIC,
                Opcode.MOVE_RESULT_OBJECT,
                Opcode.RETURN_OBJECT,
            ),
            patchedWorker.instructions.take(6).map { it.opcode },
        )

        val unitClass =
            classDef(
                "Lkotlin/Unit;",
                fields = listOf(field("Lkotlin/Unit;", "a", "Lkotlin/Unit;", static = true)),
            )
        assertTrue(resolveKotlinUnitInstanceField(unitClass).name == "a")
    }

    @Test
    fun `resolves DataTransport scheduler and callback and emits null-safe completion hook`() {
        val schedulerOwner = "Lio/ktor/client/plugins/api/c;"
        val scheduleMethod =
            method(
                schedulerOwner,
                "C",
                listOf("Lcom/google/android/datatransport/runtime/i;", "I", "Z"),
                "V",
                5,
            ) {
                add("const-string v0, \"TRuntime.JobInfoScheduler\"")
                add("const-string v1, \"Upload for context %s is already scheduled. Returning...\"")
                add("return-void")
            }
        val schedulerClass = classDef(schedulerOwner, methods = listOf(scheduleMethod))
        val (resolvedSchedClass, resolvedSchedMethod) =
            resolveDataTransportJobSchedulerMethod(listOf(schedulerClass))
        assertEquals(schedulerOwner, resolvedSchedClass.type)
        assertEquals("C", resolvedSchedMethod.name)

        val callbackOwner = "Lcom/google/android/datatransport/i;"
        val onSchedule =
            method(callbackOwner, "a", listOf("Ljava/lang/Exception;"), "V", 2) {
                add("return-void")
            }
        val callbackInterface = classDef(callbackOwner, methods = listOf(onSchedule))
        val resolvedCallback = resolveTransportScheduleCallbackMethod(callbackInterface)
        assertEquals("a", resolvedCallback.name)

        // Zero-local TransportImpl.schedule(Event, Callback) -> must expand by 2 scratch regs and invoke callback(null).
        val sendMethod =
            method(
                "Lcom/google/android/datatransport/runtime/q;",
                "a",
                listOf("Lcom/google/android/datatransport/a;", callbackOwner),
                "V",
                3,
            ) {
                add("return-void")
            }
        val mutableTransport = MutableClass(classDef("Lcom/google/android/datatransport/runtime/q;", methods = listOf(sendMethod)))
        val patchedSend =
            injectCompleteTransportScheduleIfTelemetryDisabled(
                mutableTransport,
                mutableTransport.methods.single { it.name == "a" },
                resolvedCallback,
            )
        assertEquals(
            listOf(
                Opcode.INVOKE_STATIC,
                Opcode.MOVE_RESULT,
                Opcode.IF_EQZ,
                Opcode.MOVE_OBJECT,
                Opcode.IF_EQZ,
                Opcode.CONST_4,
                Opcode.INVOKE_INTERFACE,
                Opcode.RETURN_VOID,
            ),
            patchedSend.instructions.take(8).map { it.opcode },
        )
    }

    private fun MethodImplementationBuilder.add(instruction: String) = addInstruction(instruction.toInstruction())

    private fun method(
        owner: String,
        name: String,
        parameters: List<String>,
        returnType: String,
        registers: Int,
        static: Boolean = false,
        constructor: Boolean = false,
        body: MethodImplementationBuilder.() -> Unit,
    ): ImmutableMethod =
        ImmutableMethod(
            owner,
            name,
            parameters.map { ImmutableMethodParameter(it, emptySet(), null) },
            returnType,
            AccessFlags.PUBLIC.value or
                (if (static) AccessFlags.STATIC.value else 0) or
                (if (constructor) AccessFlags.CONSTRUCTOR.value else 0),
            emptySet(),
            emptySet(),
            MethodImplementationBuilder(registers).apply(body).methodImplementation,
        )

    private fun field(
        owner: String,
        name: String,
        type: String,
        static: Boolean = false,
    ): ImmutableField =
        ImmutableField(
            owner,
            name,
            type,
            AccessFlags.PUBLIC.value or (if (static) AccessFlags.STATIC.value else 0),
            null,
            emptySet(),
            emptySet(),
        )

    private fun classDef(
        type: String,
        superclass: String = "Ljava/lang/Object;",
        fields: List<ImmutableField> = emptyList(),
        methods: List<ImmutableMethod> = emptyList(),
    ): ImmutableClassDef =
        ImmutableClassDef(
            type,
            AccessFlags.PUBLIC.value,
            superclass,
            emptyList(),
            null,
            emptySet(),
            fields,
            methods,
        )
}
