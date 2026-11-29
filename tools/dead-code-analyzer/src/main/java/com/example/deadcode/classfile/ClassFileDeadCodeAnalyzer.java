package com.example.deadcode.classfile;

import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class ClassFileDeadCodeAnalyzer {
    private static final String TABLE_ANNO = "Lcom/google/cloud/spring/data/spanner/core/mapping/Table;";
    private static final String BEAN_METHOD_ANNO = "Lorg/springframework/context/annotation/Bean;";
    private static final Pattern SIGNATURE_CLASS_PATTERN = Pattern.compile("L([^;<]+)");

    private static final Set<String> ENTRY_CLASS_ANNOS = Set.of(
        "Lorg/springframework/boot/autoconfigure/SpringBootApplication;",
        "Lorg/springframework/stereotype/Controller;",
        "Lorg/springframework/web/bind/annotation/RestController;",
        "Lorg/springframework/web/bind/annotation/ControllerAdvice;",
        "Lorg/springframework/web/bind/annotation/RestControllerAdvice;",
        "Lorg/springframework/context/annotation/Configuration;",
        TABLE_ANNO
    );

    private static final Set<String> DI_BEAN_ANNOS = Set.of(
        "Lorg/springframework/stereotype/Component;",
        "Lorg/springframework/stereotype/Service;",
        "Lorg/springframework/stereotype/Repository;",
        "Lorg/springframework/boot/context/properties/ConfigurationProperties;"
    );

    private static final Set<String> ENTRY_METHOD_ANNOS = Set.of(
        "Lorg/springframework/web/bind/annotation/RequestMapping;",
        "Lorg/springframework/web/bind/annotation/GetMapping;",
        "Lorg/springframework/web/bind/annotation/PostMapping;",
        "Lorg/springframework/web/bind/annotation/PutMapping;",
        "Lorg/springframework/web/bind/annotation/PatchMapping;",
        "Lorg/springframework/web/bind/annotation/DeleteMapping;",
        "Lorg/springframework/web/bind/annotation/ExceptionHandler;",
        "Lorg/springframework/scheduling/annotation/Scheduled;",
        "Lorg/springframework/context/event/EventListener;",
        "Ljakarta/annotation/PostConstruct;",
        "Ljakarta/annotation/PreDestroy;"
    );

    private static final List<String> FRAMEWORK_PREFIXES = List.of(
        "org/springframework/",
        "io/grpc/",
        "io/opentelemetry/",
        "com/google/cloud/spring/",
        "com/example/gateway/presentation/api/"
    );

    private static final List<String> GENERATED_PREFIXES = List.of(
        "com/example/identity/proto/",
        "com/example/todo/proto/",
        "com/example/gateway/api/",
        "com/example/gateway/presentation/api/",
        "com/example/gateway/presentation/model/",
        "com/example/todo/domain/decision/generated/"
    );

    private static final Set<String> STANDARD_IGNORED_METHODS = Set.of(
        "<init>", "<clinit>", "main", "copy", "toString", "hashCode", "equals"
    );
    private static final Set<String> ENUM_METHODS = Set.of("values", "valueOf", "getEntries");

    public record ClassInput(String module, byte[] bytes) {}

    public record MethodId(String owner, String name, String desc) {
        @Override
        public String toString() {
            return owner.replace('/', '.') + "." + name + desc;
        }
    }

    public record AnalysisReport(
        int scannedClasses,
        List<String> deadClasses,
        List<String> deadMethods,
        long elapsedMs
    ) {
        public List<String> findings() {
            List<String> all = new ArrayList<>(deadClasses.size() + deadMethods.size());
            all.addAll(deadClasses);
            all.addAll(deadMethods);
            return all;
        }
    }

    public List<ClassInput> discoverProductionClasses(Path rootDir) throws IOException {
        List<ClassInput> inputs = new ArrayList<>();
        for (String group : List.of("libs", "services")) {
            Path groupDir = rootDir.resolve(group);
            if (!Files.isDirectory(groupDir)) continue;
            try (Stream<Path> mods = Files.list(groupDir)) {
                List<Path> modDirs = mods.filter(Files::isDirectory).sorted().toList();
                for (Path modDir : modDirs) {
                    String modPath = ":" + group + ":" + modDir.getFileName();
                    for (String rel : List.of("build/classes/kotlin/main", "build/classes/java/main")) {
                        Path classDir = modDir.resolve(rel);
                        if (!Files.isDirectory(classDir)) continue;
                        try (Stream<Path> walk = Files.walk(classDir)) {
                            for (Path file : walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class")).toList()) {
                                inputs.add(new ClassInput(modPath, Files.readAllBytes(file)));
                            }
                        }
                    }
                }
            }
        }
        return inputs;
    }

    public AnalysisReport analyze(List<ClassInput> inputs) {
        ScanState state = new ScanState();
        long start = System.currentTimeMillis();
        ClassFile cf = ClassFile.of();
        for (ClassInput input : inputs) {
            scanClass(cf.parse(input.bytes()), input.module(), state);
        }
        propagateDiBeans(state);
        resolveBeanFactories(state);
        propagateSupertypeCalls(state);
        long elapsedMs = System.currentTimeMillis() - start;

        Map<String, String> deadClassMap = new LinkedHashMap<>();
        state.classModules.forEach((cls, mod) -> {
            if (!state.skippedClasses.contains(cls)
                && !state.referencedClasses.contains(cls)
                && !cls.endsWith("$Companion")) {
                deadClassMap.put(cls, mod);
            }
        });

        Map<MethodId, String> deadMethodMap = new LinkedHashMap<>();
        state.declaredMethods.forEach((method, mod) -> {
            if (!state.calledMethods.contains(method) && !deadClassMap.containsKey(method.owner())) {
                deadMethodMap.put(method, mod);
            }
        });

        List<String> deadClasses = deadClassMap.entrySet().stream()
            .sorted(Comparator.<Map.Entry<String, String>, String>comparing(Map.Entry::getValue)
                .thenComparing(Map.Entry::getKey))
            .map(e -> "class:[" + e.getValue() + "] " + e.getKey().replace('/', '.')
                + (state.diBeanClasses.contains(e.getKey()) ? " [unused bean]" : ""))
            .toList();

        List<String> deadMethods = deadMethodMap.entrySet().stream()
            .sorted(Comparator.<Map.Entry<MethodId, String>, String>comparing(Map.Entry::getValue)
                .thenComparing(e -> e.getKey().toString()))
            .map(e -> "method:[" + e.getValue() + "] " + e.getKey()
                + (state.beanFactoryMethods.containsKey(e.getKey()) ? " [unused @Bean]" : ""))
            .toList();

        return new AnalysisReport(inputs.size(), deadClasses, deadMethods, elapsedMs);
    }

    private void scanClass(ClassModel model, String module, ScanState state) {
        String cls = model.thisClass().asInternalName();
        boolean isEnum = model.flags().has(AccessFlag.ENUM);
        state.classModules.put(cls, module);

        List<String> supers = new ArrayList<>();
        model.superclass()
            .map(ClassEntry::asInternalName)
            .filter(s -> !s.equals("java/lang/Object"))
            .ifPresent(supers::add);
        for (ClassEntry iface : model.interfaces()) {
            supers.add(iface.asInternalName());
        }
        for (String sup : supers) {
            state.subtypes.computeIfAbsent(sup, _ -> new HashSet<>()).add(cls);
            state.supertypes.computeIfAbsent(cls, _ -> new HashSet<>()).add(sup);
        }

        boolean isFrameworkSub = supers.stream().anyMatch(ClassFileDeadCodeAnalyzer::isExternalFrameworkType);
        if (isFrameworkSub) state.referencedClasses.add(cls);
        if (isSkippedClass(cls, module)) state.skippedClasses.add(cls);

        boolean isTable = false;
        for (Annotation anno : readAnnotations(model)) {
            String desc = anno.className().stringValue();
            addDescriptorTypes(desc, state.referencedClasses);
            if (ENTRY_CLASS_ANNOS.contains(desc)) state.referencedClasses.add(cls);
            if (DI_BEAN_ANNOS.contains(desc)) state.diBeanClasses.add(cls);
            if (TABLE_ANNO.equals(desc)) isTable = true;
            collectAnnotationValues(anno, state.referencedClasses);
        }

        for (FieldModel field : model.fields()) {
            addDescriptorTypes(field.fieldType().stringValue(), state.referencedClasses);
            field.findAttribute(Attributes.signature())
                .ifPresent(sig -> addSignatureTypes(sig.signature().stringValue(), state.referencedClasses));
        }

        boolean isDataClass = false;
        Set<MethodId> entryMethods = new HashSet<>();
        List<MethodModel> methods = model.methods();

        for (MethodModel method : methods) {
            String name = method.methodName().stringValue();
            String desc = method.methodType().stringValue();
            MethodId id = new MethodId(cls, name, desc);
            if ("main".equals(name)) state.referencedClasses.add(cls);
            if ("copy".equals(name)) isDataClass = true;

            MethodTypeDesc mtd = method.methodTypeSymbol();
            for (ClassDesc param : mtd.parameterList()) {
                addClassDesc(param, state.referencedClasses);
            }
            method.findAttribute(Attributes.exceptions()).ifPresent(ex ->
                ex.exceptions().forEach(ce -> state.referencedClasses.add(ce.asInternalName()))
            );

            boolean isBeanMethod = false;
            for (Annotation anno : readAnnotations(method)) {
                String aDesc = anno.className().stringValue();
                addDescriptorTypes(aDesc, state.referencedClasses);
                if (ENTRY_METHOD_ANNOS.contains(aDesc)) {
                    entryMethods.add(id);
                    state.referencedClasses.add(cls);
                }
                if (BEAN_METHOD_ANNO.equals(aDesc)) isBeanMethod = true;
                collectAnnotationValues(anno, state.referencedClasses);
            }

            if (isBeanMethod) {
                String retInternal = internalNameOf(mtd.returnType());
                state.beanFactoryMethods.put(id, retInternal);
            } else {
                addClassDesc(mtd.returnType(), state.referencedClasses);
                method.findAttribute(Attributes.signature())
                    .ifPresent(sig -> addSignatureTypes(sig.signature().stringValue(), state.referencedClasses));
            }

            method.code().ifPresent(code -> scanCode(cls, code, state));
        }

        if (cls.endsWith("Kt") && methods.stream().noneMatch(m ->
            !m.flags().has(AccessFlag.SYNTHETIC) && !"<clinit>".equals(m.methodName().stringValue()))) {
            state.skippedClasses.add(cls);
        }

        if (state.skippedClasses.contains(cls) || isFrameworkSub) return;

        for (MethodModel method : methods) {
            MethodId id = new MethodId(cls, method.methodName().stringValue(), method.methodType().stringValue());
            if (!isIgnoredMethod(id, method, entryMethods.contains(id), isEnum, isDataClass, isTable)) {
                state.declaredMethods.put(id, module);
            }
        }
    }

    private void scanCode(String callerClass, CodeModel code, ScanState state) {
        for (CodeElement element : code) {
            switch (element) {
                case InvokeInstruction inv -> {
                    String owner = inv.owner().asInternalName();
                    String name = inv.name().stringValue();
                    String desc = inv.type().stringValue();
                    state.recordCall(callerClass, owner, name, desc);
                    addDescriptorTypes(desc, state.referencedClasses);
                }
                case FieldInstruction fld -> {
                    String owner = fld.owner().asInternalName();
                    if (!owner.equals(callerClass)) state.referencedClasses.add(owner);
                    addDescriptorTypes(fld.type().stringValue(), state.referencedClasses);
                }
                case TypeCheckInstruction tc -> addInternalOrArray(tc.type().asInternalName(), callerClass, state.referencedClasses);
                case NewObjectInstruction no -> {
                    String t = no.className().asInternalName();
                    if (!t.equals(callerClass)) state.referencedClasses.add(t);
                }
                case NewReferenceArrayInstruction na -> addInternalOrArray(na.componentType().asInternalName(), callerClass, state.referencedClasses);
                case NewMultiArrayInstruction nma -> addInternalOrArray(nma.arrayType().asInternalName(), callerClass, state.referencedClasses);
                case ConstantInstruction.LoadConstantInstruction ldc -> {
                    if (ldc.constantEntry() instanceof ClassEntry ce) {
                        addInternalOrArray(ce.asInternalName(), callerClass, state.referencedClasses);
                    }
                }
                case InvokeDynamicInstruction indy -> {
                    addDescriptorTypes(indy.type().stringValue(), state.referencedClasses);
                    for (var arg : indy.bootstrapArgs()) {
                        if (arg instanceof DirectMethodHandleDesc dmh) {
                            String owner = internalNameOf(dmh.owner());
                            if (owner != null) {
                                state.recordCall(callerClass, owner, dmh.methodName(), dmh.lookupDescriptor());
                            }
                        } else if (arg instanceof ClassDesc cd) {
                            addClassDesc(cd, state.referencedClasses);
                        }
                    }
                }
                default -> {}
            }
        }
    }

    private void propagateDiBeans(ScanState state) {
        ArrayDeque<String> queue = new ArrayDeque<>(state.referencedClasses);
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            String cur = queue.removeFirst();
            for (String sub : state.subtypes.getOrDefault(cur, Set.of())) {
                if (state.diBeanClasses.contains(sub) && seen.add(sub)) {
                    state.referencedClasses.add(sub);
                    queue.add(sub);
                }
            }
        }
    }

    private void resolveBeanFactories(ScanState state) {
        state.beanFactoryMethods.forEach((beanMethod, retInternal) -> {
            boolean isExternal = retInternal == null || !state.classModules.containsKey(retInternal);
            boolean isUsed = isExternal
                || state.referencedClasses.contains(retInternal)
                || state.supertypes.getOrDefault(retInternal, Set.of()).stream()
                    .anyMatch(s -> !state.classModules.containsKey(s) || state.referencedClasses.contains(s));
            if (isUsed) state.calledMethods.add(beanMethod);
        });
    }

    private void propagateSupertypeCalls(ScanState state) {
        state.calledSigsByOwner.forEach((owner, sigs) -> {
            ArrayDeque<String> queue = new ArrayDeque<>(state.subtypes.getOrDefault(owner, Set.of()));
            Set<String> seen = new HashSet<>();
            while (!queue.isEmpty()) {
                String sub = queue.removeFirst();
                if (!seen.add(sub)) continue;
                for (String sig : sigs) {
                    int idx = sig.indexOf('(');
                    state.calledMethods.add(new MethodId(sub, sig.substring(0, idx), sig.substring(idx)));
                }
                queue.addAll(state.subtypes.getOrDefault(sub, Set.of()));
            }
        });
    }

    private static List<Annotation> readAnnotations(java.lang.classfile.AttributedElement element) {
        List<Annotation> result = new ArrayList<>();
        element.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(a -> result.addAll(a.annotations()));
        element.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent(a -> result.addAll(a.annotations()));
        return result;
    }

    private static void collectAnnotationValues(Annotation anno, Set<String> out) {
        for (var elem : anno.elements()) {
            collectAnnotationValue(elem.value(), out);
        }
    }

    private static void collectAnnotationValue(AnnotationValue val, Set<String> out) {
        switch (val) {
            case AnnotationValue.OfClass c -> addDescriptorTypes(c.className().stringValue(), out);
            case AnnotationValue.OfArray arr -> arr.values().forEach(v -> collectAnnotationValue(v, out));
            case AnnotationValue.OfAnnotation nested -> {
                addDescriptorTypes(nested.annotation().className().stringValue(), out);
                collectAnnotationValues(nested.annotation(), out);
            }
            default -> {}
        }
    }

    private static boolean isExternalFrameworkType(String internalName) {
        return internalName.endsWith("ImplBase")
            || internalName.equals("java/lang/AutoCloseable")
            || internalName.equals("java/io/Closeable")
            || FRAMEWORK_PREFIXES.stream().anyMatch(internalName::startsWith);
    }

    private static boolean isSkippedClass(String internalName, String module) {
        if (module.endsWith("-proto")
            || GENERATED_PREFIXES.stream().anyMatch(internalName::startsWith)
            || internalName.contains("$inlined$")
            || internalName.contains("$WhenMappings")
            || internalName.endsWith("$DefaultImpls")) {
            return true;
        }
        int lastDollar = internalName.lastIndexOf('$');
        if (lastDollar >= 0 && lastDollar + 1 < internalName.length()) {
            String suffix = internalName.substring(lastDollar + 1);
            return suffix.chars().allMatch(Character::isDigit);
        }
        return false;
    }

    private static boolean isIgnoredMethod(
        MethodId id,
        MethodModel method,
        boolean isEntry,
        boolean isEnum,
        boolean isDataClass,
        boolean isTable
    ) {
        if (isEntry
            || method.flags().has(AccessFlag.SYNTHETIC)
            || method.flags().has(AccessFlag.BRIDGE)
            || method.flags().has(AccessFlag.ABSTRACT)) {
            return true;
        }
        String name = id.name();
        if (STANDARD_IGNORED_METHODS.contains(name)) return true;
        if (name.contains("$lambda$") || name.endsWith("$default")) return true;
        if (name.startsWith("component") && name.length() > 9 && name.substring(9).chars().allMatch(Character::isDigit)) {
            return true;
        }
        if (isEnum && ENUM_METHODS.contains(name)) return true;
        if (isDataClass && (name.startsWith("get") || name.startsWith("is"))) return true;
        if (isTable && (name.startsWith("get") || name.startsWith("set"))) return true;
        return false;
    }

    private static void addInternalOrArray(String internalOrArray, String callerClass, Set<String> out) {
        if (internalOrArray.startsWith("[")) {
            addDescriptorTypes(internalOrArray, out);
        } else if (!internalOrArray.equals(callerClass)) {
            out.add(internalOrArray);
        }
    }

    private static void addClassDesc(ClassDesc cd, Set<String> out) {
        String internal = internalNameOf(cd);
        if (internal != null) out.add(internal);
    }

    private static String internalNameOf(ClassDesc cd) {
        ClassDesc cur = cd;
        while (cur.isArray()) cur = cur.componentType();
        if (!cur.isClassOrInterface()) return null;
        String desc = cur.descriptorString(); // Lpkg/Cls;
        return desc.substring(1, desc.length() - 1);
    }

    private static void addDescriptorTypes(String desc, Set<String> out) {
        int i = 0;
        while (i < desc.length()) {
            if (desc.charAt(i) == 'L') {
                int end = desc.indexOf(';', i + 1);
                if (end > i + 1) {
                    out.add(desc.substring(i + 1, end));
                    i = end + 1;
                    continue;
                }
            }
            i++;
        }
    }

    private static void addSignatureTypes(String signature, Set<String> out) {
        Matcher m = SIGNATURE_CLASS_PATTERN.matcher(signature);
        while (m.find()) {
            out.add(m.group(1));
        }
    }

    private static final class ScanState {
        final Map<String, String> classModules = new LinkedHashMap<>();
        final Map<MethodId, String> declaredMethods = new LinkedHashMap<>();
        final Set<String> referencedClasses = new HashSet<>();
        final Set<MethodId> calledMethods = new HashSet<>();
        final Map<String, Set<String>> calledSigsByOwner = new HashMap<>();
        final Map<String, Set<String>> subtypes = new HashMap<>();
        final Map<String, Set<String>> supertypes = new HashMap<>();
        final Set<String> diBeanClasses = new HashSet<>();
        final Map<MethodId, String> beanFactoryMethods = new HashMap<>();
        final Set<String> skippedClasses = new HashSet<>();

        void recordCall(String callerClass, String owner, String name, String desc) {
            calledMethods.add(new MethodId(owner, name, desc));
            calledSigsByOwner.computeIfAbsent(owner, _ -> new HashSet<>()).add(name + desc);
            if (!owner.equals(callerClass)) referencedClasses.add(owner);
        }
    }
}
