package com.example.deadcode.classfile;

import com.example.deadcode.classfile.ClassFileDeadCodeAnalyzer.AnalysisReport;
import com.example.deadcode.classfile.ClassFileDeadCodeAnalyzer.ClassInput;
import org.junit.jupiter.api.Test;

import java.lang.classfile.Annotation;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClassFileDeadCodeAnalyzerTest {
    private final ClassFileDeadCodeAnalyzer analyzer = new ClassFileDeadCodeAnalyzer();

    private byte[] buildClass(String internalName, Consumer<ClassBuilder> spec) {
        return ClassFile.of().build(ClassDesc.ofInternalName(internalName), spec);
    }

    private RuntimeVisibleAnnotationsAttribute annos(String... descriptors) {
        List<Annotation> list = java.util.Arrays.stream(descriptors)
            .map(d -> Annotation.of(ClassDesc.ofDescriptor(d)))
            .toList();
        return RuntimeVisibleAnnotationsAttribute.of(list);
    }

    @Test
    void detectsUnreferencedMethodAndKeepsCalledMethod() {
        byte[] app = buildClass("com/example/App", cb ->
            cb.withMethodBody(
                "main",
                MethodTypeDesc.ofDescriptor("([Ljava/lang/String;)V"),
                ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                code -> code
                    .aconst_null()
                    .invokevirtual(ClassDesc.ofInternalName("com/example/Helper"), "used", MethodTypeDesc.ofDescriptor("()V"))
                    .return_()
            )
        );
        byte[] helper = buildClass("com/example/Helper", cb -> {
            cb.withMethodBody("used", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
            cb.withMethodBody("unused", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
        });

        AnalysisReport report = analyzer.analyze(List.of(new ClassInput(":app", app), new ClassInput(":app", helper)));

        assertEquals(List.of(), report.deadClasses());
        assertEquals(List.of("method:[:app] com.example.Helper.unused()V"), report.deadMethods());
    }

    @Test
    void treatsOverridingMethodAsReferencedWhenCalledViaInterface() {
        byte[] caller = buildClass("com/example/Caller", cb -> {
            cb.with(annos("Lorg/springframework/web/bind/annotation/RestController;"));
            cb.withMethod("handle", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, mb -> {
                mb.with(annos("Lorg/springframework/web/bind/annotation/GetMapping;"));
                mb.withCode(code -> code
                    .aconst_null()
                    .invokeinterface(ClassDesc.ofInternalName("com/example/Repo"), "save", MethodTypeDesc.ofDescriptor("()V"))
                    .return_());
            });
        });
        byte[] repo = buildClass("com/example/Repo", cb -> {
            cb.withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT);
            cb.withMethod("save", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT, _ -> {});
        });
        byte[] impl = buildClass("com/example/RepoImpl", cb -> {
            cb.withInterfaceSymbols(ClassDesc.ofInternalName("com/example/Repo"));
            cb.with(annos("Lorg/springframework/stereotype/Repository;"));
            cb.withMethodBody("save", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
            cb.withMethodBody("unusedExtra", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
        });

        AnalysisReport report = analyzer.analyze(List.of(
            new ClassInput(":svc", caller),
            new ClassInput(":svc", repo),
            new ClassInput(":svc", impl)
        ));

        assertEquals(List.of(), report.deadClasses());
        assertEquals(List.of("method:[:svc] com.example.RepoImpl.unusedExtra()V"), report.deadMethods());
    }

    @Test
    void detectsUninjectedSpringServiceBean() {
        byte[] deadBean = buildClass("com/example/DeadService", cb -> {
            cb.with(annos("Lorg/springframework/stereotype/Service;"));
            cb.withMethodBody("work", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
        });

        AnalysisReport report = analyzer.analyze(List.of(new ClassInput(":svc", deadBean)));

        assertEquals(List.of("class:[:svc] com.example.DeadService [unused bean]"), report.deadClasses());
        assertEquals(List.of(), report.deadMethods());
    }

    @Test
    void keepsComponentBeanAliveWhenInjectedViaGenericListParameter() {
        byte[] controller = buildClass("com/example/MyController", cb -> {
            cb.with(annos("Lorg/springframework/web/bind/annotation/RestController;"));
            cb.withMethod("<init>", MethodTypeDesc.ofDescriptor("(Ljava/util/List;)V"), ClassFile.ACC_PUBLIC, mb -> {
                mb.with(SignatureAttribute.of(MethodSignature.parseFrom("(Ljava/util/List<Lcom/example/Handler;>;)V")));
                mb.withCode(code -> code.return_());
            });
        });
        byte[] handlerIface = buildClass("com/example/Handler", cb ->
            cb.withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT)
        );
        byte[] handlerImpl = buildClass("com/example/MyHandler", cb -> {
            cb.withInterfaceSymbols(ClassDesc.ofInternalName("com/example/Handler"));
            cb.with(annos("Lorg/springframework/stereotype/Component;"));
        });

        AnalysisReport report = analyzer.analyze(List.of(
            new ClassInput(":svc", controller),
            new ClassInput(":svc", handlerIface),
            new ClassInput(":svc", handlerImpl)
        ));

        assertEquals(List.of(), report.deadClasses());
        assertEquals(List.of(), report.deadMethods());
    }

    @Test
    void detectsUnusedBeanReturningLocalTypeAndKeepsExternalBean() {
        byte[] unusedType = buildClass("com/example/UnusedLocal", _ -> {});
        byte[] config = buildClass("com/example/AppConfig", cb -> {
            cb.with(annos("Lorg/springframework/context/annotation/Configuration;"));
            cb.withMethod("unusedLocal", MethodTypeDesc.ofDescriptor("()Lcom/example/UnusedLocal;"), ClassFile.ACC_PUBLIC, mb -> {
                mb.with(annos("Lorg/springframework/context/annotation/Bean;"));
                mb.withCode(code -> code.aconst_null().areturn());
            });
            cb.withMethod("externalBean", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC, mb -> {
                mb.with(annos("Lorg/springframework/context/annotation/Bean;"));
                mb.withCode(code -> code.aconst_null().areturn());
            });
        });

        AnalysisReport report = analyzer.analyze(List.of(new ClassInput(":svc", unusedType), new ClassInput(":svc", config)));

        assertEquals(List.of("class:[:svc] com.example.UnusedLocal"), report.deadClasses());
        assertEquals(
            List.of("method:[:svc] com.example.AppConfig.unusedLocal()Lcom/example/UnusedLocal; [unused @Bean]"),
            report.deadMethods()
        );
    }

    @Test
    void ignoresKotlinDataClassBoilerplateTableSettersAndGeneratedPackages() {
        byte[] controller = buildClass("com/example/C", cb -> {
            cb.with(annos("Lorg/springframework/web/bind/annotation/RestController;"));
            cb.withMethod("get", MethodTypeDesc.ofDescriptor("()Lcom/example/Dto;"), ClassFile.ACC_PUBLIC, mb -> {
                mb.with(annos("Lorg/springframework/web/bind/annotation/GetMapping;"));
                mb.withCode(code -> code.aconst_null().areturn());
            });
        });
        byte[] dto = buildClass("com/example/Dto", cb -> {
            cb.withMethodBody("copy", MethodTypeDesc.ofDescriptor("()Lcom/example/Dto;"), ClassFile.ACC_PUBLIC, code -> code.aconst_null().areturn());
            cb.withMethodBody("component1", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC, code -> code.aconst_null().areturn());
            cb.withMethodBody("getName", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC, code -> code.aconst_null().areturn());
            cb.withMethodBody("foo$default", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> code.return_());
        });
        byte[] entity = buildClass("com/example/Entity", cb -> {
            cb.with(annos("Lcom/google/cloud/spring/data/spanner/core/mapping/Table;"));
            cb.withMethodBody("setId", MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V"), ClassFile.ACC_PUBLIC, code -> code.return_());
            cb.withMethodBody("getId", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC, code -> code.aconst_null().areturn());
        });
        byte[] generated = buildClass("com/example/gateway/presentation/model/GeneratedModel", cb ->
            cb.withMethodBody("forValue", MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V"), ClassFile.ACC_PUBLIC, code -> code.return_())
        );

        AnalysisReport report = analyzer.analyze(List.of(
            new ClassInput(":svc", controller),
            new ClassInput(":svc", dto),
            new ClassInput(":svc", entity),
            new ClassInput(":svc", generated)
        ));

        assertTrue(report.findings().isEmpty(), "Expected no findings but got: " + report.findings());
    }
}
