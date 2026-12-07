package leyline.architecture

import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import io.kotest.core.spec.style.FunSpec
import leyline.UnitTag
import leyline.architecture.EngineArchitecture.named

/**
 * Keeps Forge's desktop model out of the engine, so an embedding host can load
 * the catalog through [leyline.bridge.bootstrap.CoreCatalog] and an ahead-of-time
 * compiler, which includes only what is statically reachable, never needs
 * `FModel.initialize` or its data. [leyline.bridge.bootstrap.GameBootstrap] is
 * the one engine class that loads through `FModel`; only JVM composition roots
 * and test support call it, and the match runtime never does.
 *
 * Class level is the right granularity: a class the bytecode names is kept by
 * any compiler that follows references, and the rule holds for every engine
 * class rather than one entry point's current call graph. Forge's own GUI
 * classes that Leyline extends or calls still read `FModel.getPreferences()`;
 * that is Forge's code and outside this rule.
 */
class CatalogInitBoundaryTest :
    FunSpec({

        tags(UnitTag)

        test("only GameBootstrap names Forge's desktop model or its preferences") {
            noClasses()
                .that()
                .haveNameNotMatching(named("leyline.bridge.bootstrap.GameBootstrap"))
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("forge.model.FModel")
                .orShould()
                .dependOnClassesThat()
                .haveNameMatching(named("forge.localinstance.properties.ForgePreferences"))
                .because("the match runtime must play after a catalog load that never initializes FModel")
                .check(EngineArchitecture.mainClasses)
        }

        test("no engine class starts the desktop-model load") {
            noClasses()
                .that()
                .haveNameNotMatching(named("leyline.bridge.bootstrap.GameBootstrap"))
                .should()
                .dependOnClassesThat()
                .haveNameMatching(named("leyline.bridge.bootstrap.GameBootstrap"))
                .because("JVM composition roots and test support choose the catalog load, not the engine")
                .check(EngineArchitecture.mainClasses)
        }
    })
