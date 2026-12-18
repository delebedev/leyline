package leyline.game.data

import forge.game.ability.AbilityFactory
import forge.game.card.Card
import forge.game.card.CardFactory
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest
import leyline.tooling.headless.TestCardRegistry

/** Identity of a keyword a copy effect adds as an exception, such as the crew Imposter Mech keeps as a copy. */
class CopyExceptionKeywordTest :
    BoardTest({

        val repo = TestCardRegistry.repo

        fun mechCrewRow(): Int {
            TestCardRegistry.ensureCardRegistered("Imposter Mech")
            return repo
                .findByGrpId(repo.findGrpIdByName("Imposter Mech")!!)!!
                .abilityIds
                .map { it.first }
                .single { "crew" in repo.catalogKeywords(it) }
        }

        fun Card.becomeCopyOf(
            origin: Card,
            cause: SpellAbility,
        ) {
            addCloneState(CardFactory.getCloneStates(origin, this, cause), game.nextTimestamp)
            updateStateForView()
        }

        fun Card.mechCopyEffect(): SpellAbility = AbilityFactory.getAbility(getSVar("DBCopy"), this)

        fun Card.crewAbilities(): List<SpellAbility> = spellAbilities.filter { it.isCrew }

        test("crew the copying card adds resolves to its own crew row") {
            lateinit var mech: Card
            lateinit var bears: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                bears = addCard("Grizzly Bears", ai)
            }
            mech.becomeCopyOf(bears, mech.mechCopyEffect())

            repo.lookupGrantedKeywordAbility(mech.crewAbilities().single())?.valueOrNull() shouldBe mechCrewRow()
        }

        test("crew the copied card already prints stays the copied card's; the added duplicate is the copier's") {
            lateinit var mech: Card
            lateinit var caravan: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                caravan = addCard("Cultivator's Caravan", ai)
            }
            mech.becomeCopyOf(caravan, mech.mechCopyEffect())

            val crews = mech.crewAbilities()
            crews.map { repo.lookupGrantedKeywordAbility(it)?.valueOrNull() } shouldBe listOf(null, mechCrewRow())
        }

        test("crew with a different number than the copied card's is the copier's") {
            lateinit var mech: Card
            lateinit var suit: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                suit = addCard("Brute Suit", ai)
            }
            mech.becomeCopyOf(suit, mech.mechCopyEffect())

            val crews = mech.crewAbilities()
            crews.map { repo.lookupGrantedKeywordAbility(it)?.valueOrNull() } shouldBe listOf(null, mechCrewRow())
        }

        test("a copier copying another copier's copy names its crew row for both crews") {
            lateinit var mech: Card
            lateinit var otherMech: Card
            lateinit var bears: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                otherMech = addCard("Imposter Mech", ai)
                bears = addCard("Grizzly Bears", human)
            }
            otherMech.becomeCopyOf(bears, otherMech.mechCopyEffect())
            mech.becomeCopyOf(otherMech, mech.mechCopyEffect())

            val crews = mech.crewAbilities()
            crews.map { repo.lookupGrantedKeywordAbility(it)?.valueOrNull() } shouldBe listOf(mechCrewRow(), mechCrewRow())
        }

        test("copy of a copy keeps the duplicate exception's row") {
            lateinit var mech: Card
            lateinit var clone: Card
            lateinit var caravan: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                clone = addCard("Clone", human)
                caravan = addCard("Cultivator's Caravan", ai)
            }
            mech.becomeCopyOf(caravan, mech.mechCopyEffect())
            clone.becomeCopyOf(mech, AbilityFactory.getAbility(clone.getSVar("DBCopy"), clone))

            val crews = clone.crewAbilities()
            crews.map { repo.lookupGrantedKeywordAbility(it)?.valueOrNull() } shouldBe listOf(null, mechCrewRow())
        }

        test("copy effect hosted on another card names no row") {
            lateinit var otherMech: Card
            lateinit var target: Card
            lateinit var bears: Card
            startWithBoard { _, human, ai ->
                otherMech = addCard("Imposter Mech", human, ZoneType.Hand)
                target = addCard("Grizzly Bears", human)
                bears = addCard("Grizzly Bears", ai)
            }
            target.becomeCopyOf(bears, otherMech.mechCopyEffect())

            repo.lookupGrantedKeywordAbility(target.crewAbilities().single()).shouldBeNull()
        }

        test("copy of a copy keeps the exception's row") {
            lateinit var mech: Card
            lateinit var clone: Card
            lateinit var bears: Card
            startWithBoard { _, human, ai ->
                mech = addCard("Imposter Mech", human)
                clone = addCard("Clone", human)
                bears = addCard("Grizzly Bears", ai)
            }
            mech.becomeCopyOf(bears, mech.mechCopyEffect())
            clone.becomeCopyOf(mech, AbilityFactory.getAbility(clone.getSVar("DBCopy"), clone))

            repo.lookupGrantedKeywordAbility(clone.crewAbilities().single())?.valueOrNull() shouldBe mechCrewRow()
        }
    })
