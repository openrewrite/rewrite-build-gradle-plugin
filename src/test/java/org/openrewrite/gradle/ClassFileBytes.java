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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Edits a class file byte by byte, finding its parts by the class file format of the JVM specification (chapter 4)
 * rather than through ASM, which the code under test uses.
 */
final class ClassFileBytes {
    private static final int UTF8 = 1;
    private static final int STRING = 8;

    private final byte[] bytes;
    private final int[] constants;
    private final int poolEnd;
    private final int attributesCount;

    private ClassFileBytes(byte[] bytes) {
        this.bytes = bytes;
        int count = u2(8);
        constants = new int[count];
        int offset = 10;
        for (int i = 1; i < count; i++) {
            constants[i] = offset;
            int tag = bytes[offset] & 0xFF;
            offset += switch (tag) {
                case UTF8 -> 3 + u2(offset + 1);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> 5;
                case 5, 6 -> 9;
                case 7, STRING, 16, 19, 20 -> 3;
                case 15 -> 4;
                default -> throw new IllegalArgumentException("constant pool tag " + tag + " at " + offset);
            };
            if (tag == 5 || tag == 6) {
                i++;
            }
        }
        poolEnd = offset;
        offset += 6;
        offset += 2 + 2 * u2(offset);
        offset = skipMembers(offset);
        offset = skipMembers(offset);
        attributesCount = offset;
    }

    /**
     * The class file with the case of one letter of a string literal flipped: a change of one byte to what the class
     * does, here to its display name.
     */
    static byte[] withOneStringLiteralChanged(byte[] classFile) {
        ClassFileBytes parsed = new ClassFileBytes(classFile);
        for (int i = 1; i < parsed.constants.length; i++) {
            int offset = parsed.constants[i];
            if (offset != 0 && (classFile[offset] & 0xFF) == STRING) {
                int utf8 = parsed.constants[parsed.u2(offset + 1)];
                String text = new String(classFile, utf8 + 3, parsed.u2(utf8 + 1), StandardCharsets.UTF_8);
                if (text.contains(" ") && Character.isLetter(text.charAt(0)) && text.charAt(0) < 0x80) {
                    byte[] changed = classFile.clone();
                    changed[utf8 + 3] ^= 0x20;
                    return changed;
                }
            }
        }
        throw new IllegalArgumentException("no string literal to change");
    }

    /**
     * The class file with the first line number of its first {@code LineNumberTable} moved by one: a change of one
     * byte to the debug information alone.
     */
    static byte[] withOneLineNumberChanged(byte[] classFile) {
        ClassFileBytes parsed = new ClassFileBytes(classFile);
        int offset = parsed.poolEnd + 6;
        offset += 2 + 2 * parsed.u2(offset);
        offset = parsed.skipMembers(offset);
        int methods = parsed.u2(offset);
        offset += 2;
        for (int m = 0; m < methods; m++) {
            int attributes = parsed.u2(offset + 6);
            offset += 8;
            for (int a = 0; a < attributes; a++) {
                int length = parsed.u4(offset + 2);
                if ("Code".equals(parsed.utf8(parsed.u2(offset)))) {
                    int code = offset + 6;
                    int codeLength = parsed.u4(code + 4);
                    int handlers = code + 8 + codeLength;
                    int codeAttributes = handlers + 2 + 8 * parsed.u2(handlers);
                    int inner = codeAttributes + 2;
                    for (int c = 0; c < parsed.u2(codeAttributes); c++) {
                        if ("LineNumberTable".equals(parsed.utf8(parsed.u2(inner))) && parsed.u2(inner + 6) > 0) {
                            byte[] changed = classFile.clone();
                            // The low byte of the first entry's line_number, after its u2 count and u2 start_pc
                            changed[inner + 11] ^= 0x01;
                            return changed;
                        }
                        inner += 6 + parsed.u4(inner + 2);
                    }
                }
                offset += 6 + length;
            }
        }
        throw new IllegalArgumentException("no LineNumberTable");
    }

    /**
     * The class file with one more class attribute, whose name is added to the end of the constant pool.
     */
    static byte[] withClassAttribute(byte[] classFile, String name, byte[] content) {
        ClassFileBytes parsed = new ClassFileBytes(classFile);
        byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
        int nameIndex = parsed.u2(8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(classFile, 0, 8);
        out.writeBytes(ByteBuffer.allocate(2).putShort((short) (nameIndex + 1)).array());
        out.write(classFile, 10, parsed.poolEnd - 10);
        out.write(UTF8);
        out.writeBytes(ByteBuffer.allocate(2).putShort((short) utf8.length).array());
        out.writeBytes(utf8);
        out.write(classFile, parsed.poolEnd, parsed.attributesCount - parsed.poolEnd);
        out.writeBytes(ByteBuffer.allocate(2).putShort((short) (parsed.u2(parsed.attributesCount) + 1)).array());
        out.write(classFile, parsed.attributesCount + 2, classFile.length - parsed.attributesCount - 2);
        out.writeBytes(ByteBuffer.allocate(6).putShort((short) nameIndex).putInt(content.length).array());
        out.writeBytes(content);
        return out.toByteArray();
    }

    private int skipMembers(int offset) {
        int members = u2(offset);
        offset += 2;
        for (int m = 0; m < members; m++) {
            int attributes = u2(offset + 6);
            offset += 8;
            for (int a = 0; a < attributes; a++) {
                offset += 6 + u4(offset + 2);
            }
        }
        return offset;
    }

    private String utf8(int index) {
        int offset = constants[index];
        return new String(bytes, offset + 3, u2(offset + 1), StandardCharsets.UTF_8);
    }

    private int u2(int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    private int u4(int offset) {
        return ByteBuffer.wrap(bytes, offset, 4).getInt();
    }
}
