package leyline.game.annotations

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import leyline.testkit.SessionTest
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class ManaBracketPerActivationTest :
    SessionTest({
        // protocol: ManaPaid.source-affector
        session(
            "one activation that makes two mana is one bracket, and the frame orders without a cycle",
            puzzleFile = "data/puzzles/phyrexian-tower-sacrifice-mana.pzl",
        ) {
            val logger = LoggerFactory.getLogger(AnnotationOrderEnforcer::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                castSpellByName("Bad Moon").shouldBeTrue()
                passPriority()
            } finally {
                logger.detachAppender(appender)
            }
            val cast =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .last { gsm -> gsm.annotationsList.any { AnnotationType.ManaPaid in it.typeList } }
            val bracket =
                cast.annotationsList
                    .dropWhile { AnnotationType.AbilityInstanceCreated !in it.typeList }
                    .map { it.typeList.first() }

            assertSoftly {
                appender.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
                    .shouldBeEmpty()
                // The Tower is created, tapped and deleted once; each of its two black mana is one ManaPaid.
                bracket shouldContainExactly
                    listOf(
                        AnnotationType.AbilityInstanceCreated,
                        AnnotationType.TappedUntappedPermanent,
                        AnnotationType.UserActionTaken,
                        AnnotationType.ManaPaid,
                        AnnotationType.ManaPaid,
                        AnnotationType.AbilityInstanceDeleted,
                        AnnotationType.UserActionTaken,
                    )
            }
        }
    })
