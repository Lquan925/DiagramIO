package com.diagramio;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** Kiểm tra kiến trúc 3 tầng: API -> Nghiệp vụ (domain) -> Truy cập dữ liệu (infrastructure). */
class ArchitectureTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.diagramio");

    @Test
    void domainKhongDungFramework() {
        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "jakarta.persistence..",
                        "jakarta.servlet..",
                        "org.hibernate..",
                        "io.minio..",
                        "org.springframework.data.redis..",
                        "io.lettuce..")
                .because("tầng nghiệp vụ chỉ được dùng Java thuần")
                .check(classes);
    }

    @Test
    void domainKhongPhuThuocTangKhac() {
        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage("..api..", "..infrastructure..", "..config..")
                .because("domain không được biết đến tầng API hay tầng dữ liệu")
                .check(classes);
    }

    @Test
    void apiKhongGoiThangTangDuLieu() {
        noClasses().that().resideInAPackage("..api..")
                .should().dependOnClassesThat().resideInAPackage("..infrastructure..")
                .because("API chỉ gọi service của domain, không gọi thẳng tầng dữ liệu")
                .check(classes);
    }

    @Test
    void infrastructureKhongGoiApi() {
        noClasses().that().resideInAPackage("..infrastructure..")
                .should().dependOnClassesThat().resideInAPackage("..api..")
                .check(classes);
    }

    @Test
    void cqrsQueryKhongPhuThuocCommand() {
        noClasses().that().resideInAnyPackage("..diagram..", "..version..")
                .and().haveSimpleNameContaining("Query")
                .should().dependOnClassesThat().haveSimpleNameContaining("Command")
                .because("nhánh đọc (CQRS Query) không được phụ thuộc nhánh ghi (Command)")
                .check(classes);
    }

    @Test
    void cqrsCommandKhongPhuThuocQueryHayReadModelDanhSach() {
        noClasses().that().resideInAnyPackage("..diagram..", "..version..")
                .and().haveSimpleNameContaining("Command")
                .should().dependOnClassesThat().haveSimpleNameContaining("Query")
                .orShould().dependOnClassesThat().haveSimpleNameEndingWith("Page")
                .orShould().dependOnClassesThat().haveSimpleName("DiagramSummary")
                .orShould().dependOnClassesThat().haveSimpleName("DiagramCursor")
                .orShould().dependOnClassesThat().haveSimpleName("DiagramVersionSummary")
                .because("nhánh ghi (CQRS Command) không được phụ thuộc nhánh đọc hay các Read-Model phân trang")
                .check(classes);
    }
}
