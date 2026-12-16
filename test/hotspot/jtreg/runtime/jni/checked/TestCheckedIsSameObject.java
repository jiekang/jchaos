/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

/* @test
 * @bug 8323421
 * @summary Check IsSameObject doesn't keep the referent of a weak global
 * reference alive with Xcheck:jni
 * @key gc
 * @requires vm.gc.G1
 * @library /test/lib
 * @build sun.hotspot.WhiteBox
 * @run driver ClassFileInstaller sun.hotspot.WhiteBox
 *    sun.hotspot.WhiteBox$WhiteBoxPermission
 * @run main/othervm/native
 *    -Xbootclasspath/a:.
 *    -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *    -XX:+UseG1GC -XX:MaxTenuringThreshold=2
 *    -Xcheck:jni
 *    TestCheckedIsSameObject
 */

import sun.hotspot.WhiteBox;

public class TestCheckedIsSameObject {

    static {
        System.loadLibrary("TestCheckedIsSameObject");
    }

    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    private static volatile Object testObject = null;

    private static native void registerObject(Object o);
    private static native void unregisterObject();
    private static native boolean isCleared(boolean weakFirst);

    // Create the test object and record it both strongly and weakly.
    private static void remember() {
        Object o = new Object();
        registerObject(o);
        testObject = o;
    }

    // Remove both strong and weak references to the current test object.
    private static void forget() {
        unregisterObject();
        testObject = null;
    }

    // Repeatedly perform young-only GC until o is in the old generation.
    private static void gcUntilOld(Object o) {
        while (!WB.isObjectInOldGen(o)) {
            WB.youngGC();
        }
    }

    // Verify weak ref is cleared if it is compared to null during marking.
    private static void check() {
        try {
            remember();
            gcUntilOld(testObject);
            // Block concurrent cycle until we're ready.
            WB.requestConcurrentGCPhase("IDLE");
            testObject = null; // Discard strong ref
            // Run through mark_from_roots.
            WB.requestConcurrentGCPhase("BEFORE_REMARK");
            if (isCleared(true) || isCleared(false)) {
                throw new RuntimeException("unexpected clear during mark");
            }
            // Finish collection, including reference processing.
            // Block any further cycles while we finish the check.
            WB.requestConcurrentGCPhase("IDLE");
            if (!isCleared(true) || !isCleared(false)) {
                throw new RuntimeException("IsSameObject kept the referent alive");
            }
        } finally {
            // Remove request.
            WB.requestConcurrentGCPhase("ANY");
            forget();
        }
    }

    public static void main(String[] args) {
        check();
    }
}
