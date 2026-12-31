package io.github.tehcneko.telespeed;

import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.ClassDataList;
import org.luckypray.dexkit.result.FieldData;
import org.luckypray.dexkit.result.FieldUsingType;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;
import org.luckypray.dexkit.result.UsingFieldData;
import org.luckypray.dexkit.result.UsingNumberData;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Last-resort hook discovery for Telegram builds whose obfuscation map is unknown.
 *
 * <p>Telegram keeps a few diagnostic strings in FileLoadOperation. DexKit finds the class that
 * contains one of those strings, then the class's no-arg methods are classified by the fields
 * they write. The actual field values are matched at runtime, so no obfuscated field names are
 * required.</p>
 */
final class GenericHookFinder {
    private static final String TAG = "TeleSpeed";

    private static final String[] ANCHORS = {
            "debug_loading: restart with small chunk",
            "debug_loading: ",
            "FileLoadOperation "
    };

    interface Callback {
        void onFound(HookSpec spec);

        void onNotFound(String reason);
    }

    static final class HookSpec {
        final String className;
        final Method updateParams;
        final Method updateByteBudget;
        final Method start;
        final List<Field> updateParamsIntFields;
        final List<Field> updateByteBudgetBooleanFields;
        final List<Field> updateByteBudgetIntFields;

        HookSpec(String className,
                 Method updateParams,
                 Method updateByteBudget,
                 Method start,
                 List<Field> updateParamsIntFields,
                 List<Field> updateByteBudgetBooleanFields,
                 List<Field> updateByteBudgetIntFields) {
            this.className = className;
            this.updateParams = updateParams;
            this.updateByteBudget = updateByteBudget;
            this.start = start;
            this.updateParamsIntFields = updateParamsIntFields;
            this.updateByteBudgetBooleanFields = updateByteBudgetBooleanFields;
            this.updateByteBudgetIntFields = updateByteBudgetIntFields;
        }
    }

    static {
        try {
            System.loadLibrary("dexkit");
        } catch (Throwable t) {
            Log.e(TAG, "Cannot load libdexkit", t);
        }
    }

    private GenericHookFinder() {
    }

    static void findAndHook(String packageName, ClassLoader classLoader, String apkPath, Callback callback) {
        new Thread(() -> {
            try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
                ClassData classData = findTargetClass(bridge);
                if (classData == null) {
                    callback.onNotFound("FileLoadOperation class not found");
                    return;
                }

                MethodData start = findStartMethod(bridge, classData);
                if (start == null) {
                    callback.onNotFound("start method not found in " + classData.getName());
                    return;
                }

                MethodData updateByteBudget = findUpdateByteBudget(classData, start);
                MethodData updateParams = findUpdateParams(classData, start, updateByteBudget);
                if (updateParams == null) {
                    callback.onNotFound("updateParams not found in " + classData.getName());
                    return;
                }

                HookSpec spec = buildSpec(classData, start, updateParams, updateByteBudget, classLoader);
                callback.onFound(spec);
            } catch (Throwable t) {
                Log.e(TAG, "DexKit discovery failed for " + packageName, t);
                callback.onNotFound(t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }, "TeleSpeed-DexKit").start();
    }

    private static ClassData findTargetClass(DexKitBridge bridge) {
        // Telegram 13.4+ moved FileLoadOperation out of org.telegram.messenger into the
        // default package, which searchPackages cannot reach. Try the known package first
        // (fast and precise), then fall back to an unbounded scan of every class.
        ClassData best = searchTargetClass(bridge, Collections.singletonList("org.telegram.messenger"));
        if (best == null) {
            best = searchTargetClass(bridge, null);
        }
        return best;
    }

    private static ClassData searchTargetClass(DexKitBridge bridge, List<String> packages) {
        for (String anchor : ANCHORS) {
            var query = FindClass.create()
                    .matcher(ClassMatcher.create().usingStrings(Collections.singletonList(anchor)));
            if (packages != null) {
                query.searchPackages(packages);
            }
            ClassDataList classes = bridge.findClass(query);

            ClassData best = null;
            for (ClassData candidate : classes) {
                // FileLoadOperation has dozens of fields; lambda/helper classes do not.
                if (candidate.getFieldCount() < 10) {
                    continue;
                }
                if (best == null || candidate.getFieldCount() > best.getFieldCount()) {
                    best = candidate;
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static MethodData findStartMethod(DexKitBridge bridge, ClassData classData) {
        for (String anchor : ANCHORS) {
            MethodDataList methods = bridge.findMethod(FindMethod.create()
                    .searchInClass(Collections.singletonList(classData))
                    .matcher(MethodMatcher.create().usingStrings(Collections.singletonList(anchor))));

            MethodData fallback = null;
            for (MethodData method : methods) {
                if (method.getParamCount() == 0 && "void".equals(method.getReturnTypeName())) {
                    return method;
                }
                if (fallback == null) {
                    fallback = method;
                }
            }
            if (fallback != null) {
                return fallback;
            }
        }
        return null;
    }

    /**
     * Finds the method that applies the reference chunk-size/request-count policy.
     *
     * <p>Selecting by how many fields the method writes is brittle: the number and the types of
     * those fields changed in every recent Telegram release (13.2 wrote six ints, 13.5 writes
     * one int plus two bytes). The chunk-size constants are far more stable, so the method is
     * chosen by the numeric literals it loads and the field count is only a tie-breaker.</p>
     */
    private static MethodData findUpdateParams(ClassData classData, MethodData start, MethodData byteBudget) {
        MethodData best = null;
        long bestScore = Long.MIN_VALUE;
        for (MethodData method : classData.getMethods()) {
            if (method.getParamCount() != 0
                    || !"void".equals(method.getReturnTypeName())
                    || !method.isMethod()) {
                continue;
            }
            if (isSameMethod(method, start) || isSameMethod(method, byteBudget)) {
                continue;
            }
            // The chunk-size policy only sets counters. A gate flag would mean this is the
            // byte-budget method instead, which must not be picked here.
            if (!writtenFields(method, "boolean").isEmpty()) {
                continue;
            }
            List<FieldData> numeric = writtenFields(method, "int", "byte", "short");
            if (numeric.size() < 2) {
                continue;
            }
            long score = countChunkConstants(method) * 10L + numeric.size();
            if (score > bestScore) {
                bestScore = score;
                best = method;
            }
        }
        return best;
    }

    /**
     * Counts the literals that only the chunk-size policy loads: 512 KiB and 1 MiB, plus the
     * default 128 KiB that also appears elsewhere.
     */
    private static int countChunkConstants(MethodData method) {
        int hits = 0;
        for (UsingNumberData number : method.getUsingNumbers()) {
            int value;
            try {
                // Long literals cannot be read as an int; they are never chunk sizes here.
                if (number.getBitWidth() > 32) {
                    continue;
                }
                value = number.intValue();
            } catch (Throwable t) {
                continue;
            }
            if (value == 1024 * 512 || value == 1024 * 1024) {
                hits += 2;
            } else if (value == 1024 * 128) {
                hits += 1;
            }
        }
        return hits;
    }

    /**
     * Finds the byte-budget method. It is the only no-arg method that flips a boolean gate and
     * recomputes a request count in the same body, and {@code start()} calls it right after
     * picking the chunk size.
     */
    private static MethodData findUpdateByteBudget(ClassData classData, MethodData start) {
        List<MethodData> candidates = new ArrayList<>();
        for (MethodData method : classData.getMethods()) {
            if (method.getParamCount() != 0
                    || !"void".equals(method.getReturnTypeName())
                    || !method.isMethod()) {
                continue;
            }
            if (isSameMethod(method, start)) {
                continue;
            }
            int writtenInts = writtenFields(method, "int", "byte", "short").size();
            int writtenBooleans = writtenFields(method, "boolean").size();
            if (writtenInts >= 1 && writtenBooleans == 1) {
                candidates.add(method);
            }
        }
        return preferInvokedBy(start, candidates);
    }

    private static boolean isSameMethod(MethodData method, MethodData other) {
        return other != null && method.getDescriptor().equals(other.getDescriptor());
    }

    private static MethodData preferInvokedBy(MethodData start, List<MethodData> candidates) {
        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }

        MethodDataList invokes = start.getInvokes();
        for (MethodData candidate : candidates) {
            for (MethodData invoke : invokes) {
                if (candidate.getDescriptor().equals(invoke.getDescriptor())) {
                    return candidate;
                }
            }
        }
        return candidates.get(0);
    }

    private static boolean isWrittenBy(FieldData field, MethodData method) {
        for (MethodData writer : field.getWriters()) {
            if (writer.getDescriptor().equals(method.getDescriptor())) {
                return true;
            }
        }
        return false;
    }

    private static List<FieldData> writtenFields(MethodData method, String... typeNames) {
        Set<String> types = new HashSet<>(Arrays.asList(typeNames));
        List<FieldData> fields = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (UsingFieldData usingField : method.getUsingFields()) {
            if (usingField.getUsingType() != FieldUsingType.Write) {
                continue;
            }
            FieldData field = usingField.getField();
            if (types.contains(field.getTypeName()) && seen.add(field.getDescriptor())) {
                fields.add(field);
            }
        }
        return fields;
    }

    private static HookSpec buildSpec(ClassData classData,
                                      MethodData start,
                                      MethodData updateParams,
                                      MethodData updateByteBudget,
                                      ClassLoader classLoader) throws Exception {
        Method startMethod = start.getMethodInstance(classLoader);
        Method updateParamsMethod = updateParams == null ? null : updateParams.getMethodInstance(classLoader);
        Method updateByteBudgetMethod = updateByteBudget == null ? null : updateByteBudget.getMethodInstance(classLoader);

        // Telegram 13.4+ stores the request counters as byte; keep every small integer type.
        List<FieldData> paramFieldData = writtenFields(updateParams, "int", "byte", "short");
        List<FieldData> byteBooleanFieldData = updateByteBudget == null
                ? Collections.emptyList()
                : writtenFields(updateByteBudget, "boolean");
        List<FieldData> byteIntFieldData = updateByteBudget == null
                ? Collections.emptyList()
                : writtenFields(updateByteBudget, "int", "byte", "short");

        // currentMaxDownloadRequests is written by both updateDownloadByteBudget and start;
        // downloadConnectionsCount is only written by updateDownloadByteBudget. Prefer the
        // field that start also writes so we do not corrupt the connection pool size.
        FieldData currentMaxField = null;
        for (FieldData field : byteIntFieldData) {
            if (isWrittenBy(field, start)) {
                currentMaxField = field;
                break;
            }
        }
        if (currentMaxField != null) {
            byteIntFieldData = Collections.singletonList(currentMaxField);
        }

        return new HookSpec(
                classData.getName(),
                updateParamsMethod,
                updateByteBudgetMethod,
                startMethod,
                toFields(paramFieldData, classLoader),
                toFields(byteBooleanFieldData, classLoader),
                toFields(byteIntFieldData, classLoader)
        );
    }

    private static List<Field> toFields(List<FieldData> fieldData, ClassLoader classLoader) {
        List<Field> fields = new ArrayList<>();
        for (FieldData data : fieldData) {
            try {
                Field field = data.getFieldInstance(classLoader);
                field.setAccessible(true);
                fields.add(field);
            } catch (Throwable t) {
                Log.w(TAG, "Cannot resolve field " + data.getFieldName(), t);
            }
        }
        return fields;
    }
}
