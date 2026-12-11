/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.gradle;

import org.objectweb.asm.Attribute;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;

import java.util.function.UnaryOperator;

/**
 * Writes a class file back as a recipe proof pin is taken of it: read by ASM's {@link ClassReader} with no parsing
 * options, and written by {@code new ClassWriter(0)} without its {@code LineNumberTable}, {@code LocalVariableTable},
 * {@code LocalVariableTypeTable}, {@code SourceFile} and {@code SourceDebugExtension} attributes. Every other part is
 * written as it was read, {@code MethodParameters} among them, which {@link ClassReader#SKIP_DEBUG} would also drop.
 * <p>
 * A writer started empty rebuilds the constant pool from what remains, so the names only those five attributes used,
 * of local variables and of the source file, go with them. Nothing is computed, so the stack map frames and maximum
 * stack sizes are written as javac wrote them, and no other class is loaded.
 * <p>
 * ASM would copy an attribute it does not know as raw bytes, and any constant pool index in them would then point at
 * the wrong entry of the rebuilt pool. Such a class is refused with an {@link IllegalArgumentException}.
 * <p>
 * Only {@link ProofPin} loads this class, against the ASM release that pins are made with: the build's own classpath
 * carries whichever ASM release rewrite needs.
 */
public final class ProofPinWriter implements UnaryOperator<byte[]> {

    @Override
    public byte[] apply(byte[] classFile) {
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(classFile).accept(new WithoutDebugAttributes(writer), 0);
        return writer.toByteArray();
    }

    private static void refuseUnknown(Attribute attribute) {
        if (attribute.isUnknown()) {
            throw new IllegalArgumentException("it has a " + attribute.type + " attribute, which ASM does not know");
        }
    }

    private static final class WithoutDebugAttributes extends ClassVisitor {
        WithoutDebugAttributes(ClassVisitor next) {
            super(Opcodes.ASM9, next);
        }

        @Override
        public void visitSource(String source, String debug) {
            // SourceFile and SourceDebugExtension
        }

        @Override
        public void visitAttribute(Attribute attribute) {
            refuseUnknown(attribute);
            super.visitAttribute(attribute);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            return new FieldVisitor(Opcodes.ASM9, super.visitField(access, name, descriptor, signature, value)) {
                @Override
                public void visitAttribute(Attribute attribute) {
                    refuseUnknown(attribute);
                    super.visitAttribute(attribute);
                }
            };
        }

        @Override
        public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
            return new RecordComponentVisitor(Opcodes.ASM9, super.visitRecordComponent(name, descriptor, signature)) {
                @Override
                public void visitAttribute(Attribute attribute) {
                    refuseUnknown(attribute);
                    super.visitAttribute(attribute);
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                         String[] exceptions) {
            return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                @Override
                public void visitLineNumber(int line, Label start) {
                    // LineNumberTable
                }

                @Override
                public void visitLocalVariable(String name, String descriptor, String signature, Label start,
                                               Label end, int index) {
                    // LocalVariableTable and LocalVariableTypeTable
                }

                @Override
                public void visitAttribute(Attribute attribute) {
                    // Attributes of the method and of its Code attribute
                    refuseUnknown(attribute);
                    super.visitAttribute(attribute);
                }
            };
        }
    }
}
