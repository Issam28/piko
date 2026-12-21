/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.premium

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction22c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import kotlin.test.Test
import kotlin.test.assertEquals

class HideSubscriptionsPatchTest {
    @Test
    fun `resolveFieldsByToStringLabels handles paired R8 StringBuilder helpers across calls`() {
        val helperDescriptor = "Lcom/example/Helper;"
        val modelDescriptor = "Lcom/x/models/FriendshipFixture;"
        val sb = "Ljava/lang/StringBuilder;"
        val str = "Ljava/lang/String;"

        // Helper.pair(sb, z1, label1, z2, label2) -> sb.append(z1).append(label1).append(z2).append(label2)
        val appendBool = ImmutableMethodReference(sb, "append", listOf("Z"), sb)
        val appendStr = ImmutableMethodReference(sb, "append", listOf(str), sb)
        val helperMethod =
            ImmutableMethod(
                helperDescriptor,
                "pair",
                listOf(
                    ImmutableMethodParameter(sb, null, null),
                    ImmutableMethodParameter("Z", null, null),
                    ImmutableMethodParameter(str, null, null),
                    ImmutableMethodParameter("Z", null, null),
                    ImmutableMethodParameter(str, null, null),
                ),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    5,
                    listOf(
                        ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0, appendBool),
                        ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 2, 0, 0, 0, appendStr),
                        ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 3, 0, 0, 0, appendBool),
                        ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 4, 0, 0, 0, appendStr),
                        ImmutableInstruction10x(Opcode.RETURN_VOID),
                    ),
                    null,
                    null,
                ),
            )
        val helperClass =
            ImmutableClassDef(
                helperDescriptor,
                AccessFlags.PUBLIC.value,
                "Ljava/lang/Object;",
                null,
                null,
                null,
                null,
                listOf(helperMethod),
            )

        val fieldM = ImmutableFieldReference(modelDescriptor, "m", "Z")
        val fieldN = ImmutableFieldReference(modelDescriptor, "n", "Z")
        val fieldO = ImmutableFieldReference(modelDescriptor, "o", "Z")
        val fieldP = ImmutableFieldReference(modelDescriptor, "p", "Z")
        val pairRef = ImmutableMethodReference(helperDescriptor, "pair", listOf(sb, "Z", str, "Z", str), "V")

        // Model.toString(): p0 = v5
        val toStringMethod =
            ImmutableMethod(
                modelDescriptor,
                "toString",
                emptyList(),
                str,
                AccessFlags.PUBLIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    6,
                    listOf(
                        ImmutableInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference(", isSuperFollowingMe=")),
                        ImmutableInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference(", isSuperFollowedByMe=")),
                        ImmutableInstruction22c(Opcode.IGET_BOOLEAN, 3, 5, fieldM),
                        ImmutableInstruction22c(Opcode.IGET_BOOLEAN, 4, 5, fieldN),
                        ImmutableInstruction35c(Opcode.INVOKE_STATIC, 5, 0, 3, 1, 4, 2, pairRef),
                        ImmutableInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference(", isSuperFollowEligible=")),
                        ImmutableInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference(")")),
                        ImmutableInstruction22c(Opcode.IGET_BOOLEAN, 3, 5, fieldO),
                        ImmutableInstruction22c(Opcode.IGET_BOOLEAN, 4, 5, fieldP),
                        ImmutableInstruction35c(Opcode.INVOKE_STATIC, 5, 0, 3, 1, 4, 2, pairRef),
                        ImmutableInstruction11x(Opcode.RETURN_OBJECT, 1),
                    ),
                    null,
                    null,
                ),
            )

        val classes: Map<String, ClassDef> = mapOf(helperDescriptor to helperClass)
        val resolved =
            toStringMethod.resolveFieldsByToStringLabels(
                labels = listOf(", isSuperFollowingMe=", ", isSuperFollowedByMe=", ", isSuperFollowEligible="),
                classByType = classes::get,
            )

        assertEquals(fieldN.toString(), resolved.getValue(", isSuperFollowingMe=").toString())
        assertEquals(fieldO.toString(), resolved.getValue(", isSuperFollowedByMe=").toString())
        assertEquals(fieldP.toString(), resolved.getValue(", isSuperFollowEligible=").toString())
    }

    @Test
    fun `resolveProfileUserActiveCreatorField proves field copied from Friendship isSuperFollowEligible`() {
        val friendshipType = "Lcom/x/models/j3;"
        val profileUserType = "Lcom/x/models/m8;"
        val eligibleField = ImmutableFieldReference(friendshipType, "p", "Z")
        val activeCreatorField = ImmutableFieldReference(profileUserType, "I", "Z")
        val ctor =
            ImmutableMethod(
                profileUserType,
                "<init>",
                listOf(ImmutableMethodParameter(friendshipType, null, null)),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.CONSTRUCTOR.value,
                null,
                null,
                ImmutableMethodImplementation(
                    3,
                    listOf(
                        ImmutableInstruction22c(Opcode.IGET_BOOLEAN, 0, 2, eligibleField),
                        ImmutableInstruction22c(Opcode.IPUT_BOOLEAN, 0, 1, activeCreatorField),
                        ImmutableInstruction10x(Opcode.RETURN_VOID),
                    ),
                    null,
                    null,
                ),
            )
        val profileClass =
            ImmutableClassDef(
                profileUserType,
                AccessFlags.PUBLIC.value,
                "Ljava/lang/Object;",
                null,
                null,
                null,
                null,
                listOf(ctor),
            )

        val resolved = resolveProfileUserActiveCreatorField(profileClass, eligibleField)
        assertEquals(activeCreatorField.toString(), resolved.toString())
    }
}
