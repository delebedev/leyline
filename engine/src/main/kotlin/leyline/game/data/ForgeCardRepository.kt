package leyline.game.data

import forge.StaticData
import forge.card.CardRules
import forge.card.ICardFace
import forge.game.card.CounterEnumType
import forge.game.cost.Cost
import forge.game.cost.CostDiscard
import forge.game.cost.CostPartMana
import forge.game.cost.CostPayLife
import forge.game.cost.CostPutCounter
import forge.game.cost.CostRemoveCounter
import forge.game.cost.CostSacrifice
import forge.game.cost.CostTap
import forge.game.keyword.Keyword
import forge.localinstance.properties.ForgeConstants
import forge.util.TextUtil
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.bridge.bootstrap.PreviewSchemes
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.manaTokensToPairs
import leyline.game.InMemoryCardRepository
import leyline.game.codes.SlotKind
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SuperType
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.HexFormat

/** Forge-backed card metadata with catalog-scoped GRE identities. */
class ForgeCardRepository private constructor(
    private val cardIndexByName: Map<String, Int>,
    internal val catalogIdentityIds: Map<String, Int>,
    private val faceAliases: Map<String, List<FaceAlias>>,
    val catalogVersion: String,
    flavorNames: Map<String, List<FlavorName>>,
    private val forgeAbilityTexts: Map<String, String>,
) : CardRepository {
    private val rows = InMemoryCardRepository().also(RingCatalog::register).also(MonarchCatalog::register)
    internal val printings = ForgePrintings()
    private val loading = mutableSetOf<String>()

    /** Rows whose effect makes a choice the permanent remembers: ChooseType, ChooseColor or NameCard. */
    private val choiceAbilityIds: MutableSet<Int> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()
    private val tokens = mutableMapOf<String, MutableSet<Int>>()
    private val tokenScripts = mutableMapOf<Int, String>()
    private val primaryIds = cardIndexByName.values.map { CARD_BASE + it }.toSet()
    private val primaryNameById = cardIndexByName.entries.associate { (name, index) -> CARD_BASE + index to name }
    private val primaryNamesByLookup = cardIndexByName.keys.groupBy(::lookupKey)
    private val faceAliasesByParent = faceAliases.values.flatten().groupBy(FaceAlias::parentName)
    private val faceAliasesByLookup = faceAliases.values.flatten().groupBy { lookupKey(it.name) }
    private val combinedNamesByParent =
        faceAliasesByParent.mapValues { (parentName, aliases) ->
            if (aliases.size == 1 && " // " !in parentName) "$parentName // ${aliases.single().name}" else null
        }
    private val combinedParentsByLookup =
        combinedNamesByParent.entries
            .mapNotNull { (parentName, combinedName) -> combinedName?.let { lookupKey(it) to parentName } }
            .groupBy({ it.first }, { it.second })

    /**
     * Flavor names that identify exactly one card: a name that folds to another
     * card's primary, face or combined name, or that two cards print, is left out.
     */
    private val flavorNamesByParent: Map<String, List<FlavorName>> =
        run {
            val taken = primaryNamesByLookup.keys + faceAliasesByLookup.keys + combinedParentsByLookup.keys
            val parentsByKey =
                flavorNames.entries
                    .flatMap { (parentName, names) -> names.map { lookupKey(it.name) to parentName } }
                    .groupBy({ it.first }, { it.second })
                    .mapValues { it.value.distinct() }
            flavorNames
                .mapValues { (_, names) ->
                    names.filter { lookupKey(it.name) !in taken && parentsByKey.getValue(lookupKey(it.name)).size == 1 }
                }.filterValues(List<FlavorName>::isNotEmpty)
        }
    private val flavorsByName =
        flavorNamesByParent.entries
            .flatMap { (parentName, names) -> names.map { it.name to (parentName to it) } }
            .toMap()
    private val flavorParentsByLookup = flavorsByName.entries.associate { (name, flavor) -> lookupKey(name) to flavor.first }

    private val looseDeckNames: LooseDeckNames by lazy {
        LooseDeckNames(
            listOf(
                cardIndexByName.keys.map { it to it },
                buildList {
                    faceAliases.values.flatten().forEach { add(it.name to it.parentName) }
                    combinedNamesByParent.forEach { (parentName, combinedName) -> combinedName?.let { add(it to parentName) } }
                    flavorsByName.forEach { (name, flavor) -> add(name to flavor.first) }
                },
            ),
        )
    }

    private val faceAliasById =
        faceAliases.values.flatten().associateBy { alias -> catalogIdentityIds.getValue(alias.identityKey) }
    internal val identityKeys = primaryNameById.mapValuesTo(linkedMapOf()) { (_, name) -> "card:$name" }
    private val keywordBases =
        KeywordAbilityIds::class.java.fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .associate { normalize(it.name) to it.getInt(null) }

    companion object {
        private const val CARD_BASE = 200_000_000
        private const val DERIVED_ID_BASE = 300_000_000

        /** Forge's opening-hand action keyword; its row carries the client's opening-hand category. */
        private const val OPENING_HAND_KEYWORD = "MayEffectFromOpeningHand"
        private const val KEYWORD_CATEGORY = 8

        /** Catalog base of a Saga chapter's trigger row, as in the client's card data. */
        internal const val CHAPTER_BASE_ID = 166

        /** Chapter numbers a `Chapter:<count>:<variables>` keyword declares; none for any other row. */
        private fun chapterNumbers(raw: String): IntRange =
            raw
                .takeIf { it.startsWith("Chapter:") }
                ?.split(':')
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?.let { 1..it } ?: IntRange.EMPTY

        private fun chapterVariable(
            keyword: String,
            chapter: Int,
        ): String? =
            keyword
                .split(':')
                .getOrNull(2)
                ?.split(',')
                ?.getOrNull(chapter - 1)
                ?.trim()

        /**
         * The printed paragraph for [chapter]: the one whose numerals ("I, II, III —") include it, with
         * the mode lines that follow it.
         */
        private fun chapterText(
            printedText: String,
            chapter: Int,
        ): String? {
            val lines = printedText.split("\\n", "\n").map(String::trim)
            val start =
                lines.indexOfFirst { line ->
                    val numerals = line.substringBefore(" — ", "")
                    numerals.isNotEmpty() && TextUtil.toRoman(chapter) in numerals.split(',').map(String::trim)
                }
            if (start < 0) return null
            val modes = lines.drop(start + 1).takeWhile { it.startsWith("•") }
            return (listOf(lines[start]) + modes).joinToString("\n")
        }

        /** An opening-hand keyword reads as its effect's description, never as its script declaration. */
        private fun openingHandText(
            raw: String,
            kind: SlotKind,
            variables: Map<String, String>,
        ): String? =
            raw
                .takeIf { kind == SlotKind.Keyword && it.substringBefore(":") == OPENING_HAND_KEYWORD }
                ?.let { keyword -> keyword.split(":").getOrNull(1)?.let(variables::get) }
                ?.let(::parseParams)
                ?.get("SpellDescription")

        private fun categoryOf(keyword: String): Int =
            if (keyword.substringBefore(":") == OPENING_HAND_KEYWORD) OPENING_HAND_ABILITY_CATEGORY else KEYWORD_CATEGORY

        private val descriptor: ForgeCatalogDescriptor by lazy {
            ForgeCatalog.awaitLoaded()
            StaticData.instance().ensureAllCardsLoaded()
            val ordinaryNames =
                StaticData
                    .instance()
                    .commonCards.uniqueCards
                    .map { it.name }
                    .distinct()
                    .sorted()
            val tokenScripts =
                Files
                    .list(Paths.get(ForgeConstants.TOKEN_DATA_DIR))
                    .use { paths ->
                        paths
                            .filter(Files::isRegularFile)
                            .map { it.fileName.toString() }
                            .filter { it.endsWith(".txt") }
                            .map { it.removeSuffix(".txt") }
                            .sorted()
                            .toList()
                    }
            // Append the preview subset so existing card and ability ids keep their indices.
            val schemes = PreviewSchemes.deck().map { it.rules }
            val names = ordinaryNames + schemes.map { it.name }
            val ordinaryKeys =
                (
                    ordinaryNames.flatMap { definitionKeys(requireNotNull(StaticData.instance().commonCards.getCard(it)).rules) } +
                        tokenScripts.flatMap(::tokenDefinitionKeys)
                ).distinct()
                    .sorted()
            val keys = (ordinaryKeys + schemes.flatMap(::definitionKeys).sorted()).distinct()
            val identityIds = keys.withIndex().associate { it.value to DERIVED_ID_BASE + it.index }
            val aliases = ordinaryNames.flatMap(::faceAliases)
            val flavorNames = ordinaryNames.associateWith(::flavorNames).filterValues(List<FlavorName>::isNotEmpty)
            require(DERIVED_ID_BASE.toLong() + keys.size <= Int.MAX_VALUE) { "Card catalog exceeds the GRE identity range" }
            ForgeCatalogDescriptor(
                names.withIndex().associate { it.value to it.index },
                identityIds,
                aliases.groupBy { it.name },
                definitionVersion(names),
                flavorNames,
            )
        }

        /**
         * Materializes the complete catalog the host loaded through [leyline.bridge.bootstrap.ForgeCatalog]
         * before deriving its identity set. Forge's own descriptions of undescribed ability lines
         * come only with an index ([writeCatalogIndex]); here such a keyword action reads as its script line.
         */
        fun open(): ForgeCardRepository = create(descriptor)

        /**
         * Reads a generated identity index after the host initializes its Forge catalog.
         * The host must hash the actual packaged resource bytes for [resourceSha256].
         * This method checks the index's stored digest, not the archive bytes.
         */
        fun open(
            indexPath: Path,
            resourceSha256: String,
        ): ForgeCardRepository = create(ForgeCatalogIndex.read(indexPath, resourceSha256))

        /**
         * Export from the host-loaded catalog, fully materialized, using the exact packaged resource hash.
         * The index also carries the descriptions Forge writes for undescribed ability lines
         * ([ForgeAbilityDescriptions]), so no host builds Forge objects to read them.
         */
        fun writeCatalogIndex(
            path: Path,
            resourceSha256: String,
        ) {
            val described = descriptor.copy(abilityTexts = ForgeAbilityDescriptions.describe(descriptor.identityIds.keys))
            ForgeCatalogIndex.write(path, resourceSha256, described)
        }

        private fun create(descriptor: ForgeCatalogDescriptor): ForgeCardRepository =
            ForgeCardRepository(
                descriptor.indexes,
                descriptor.identityIds,
                descriptor.faceAliases,
                descriptor.version,
                descriptor.flavorNames,
                descriptor.abilityTexts,
            )

        /**
         * Printings such as Universes Within give a card other printed names.
         * Forge records each as a flavor-named functional variant: the variant's
         * display name, each face's flavor name, and for a two-face card the
         * combined `A // B` name, where a face without a flavor name keeps its own.
         */
        private fun flavorNames(name: String): List<FlavorName> {
            val rules = requireNotNull(StaticData.instance().commonCards.getCard(name)).rules
            val faces = rules.allFaces
            val ownNames = faces.map(ICardFace::getName).toSet() + rules.name
            return rules.supportedFunctionalVariants
                .orEmpty()
                .sorted()
                .flatMap { variant ->
                    val faceFlavors = faces.map { it.getFunctionalVariant(variant)?.flavorName }
                    if (faceFlavors.all { it == null }) return@flatMap emptyList()
                    val display = rules.getDisplayNameForVariant(variant)
                    val combined =
                        if (faces.size == 2 && display?.contains(" // ") != true) {
                            faces.indices.joinToString(" // ") { faceFlavors[it] ?: faces[it].name }
                        } else {
                            null
                        }
                    listOfNotNull(display?.let(::FlavorName)) +
                        faces.indices.mapNotNull { index ->
                            faceFlavors[index]?.let { FlavorName(it, faces[index].name.takeIf { face -> face != rules.name }) }
                        } +
                        listOfNotNull(combined?.let(::FlavorName))
                }.filter { it.name !in ownNames }
                .distinctBy(FlavorName::name)
        }

        private fun faceAliases(name: String): List<FaceAlias> {
            val rules = requireNotNull(StaticData.instance().commonCards.getCard(name)).rules
            return rules.allFaces.mapIndexedNotNull { index, face ->
                if (face.name == rules.name) {
                    null
                } else {
                    FaceAlias(
                        face.name,
                        rules.name,
                        faceIdentityKey(rules, index),
                        canonicalizeToParent = rules.splitType.name in setOf("Split", "Specialize"),
                    )
                }
            }
        }

        private fun definitionKeys(rules: CardRules): List<String> {
            return buildList {
                rules.allFaces.forEachIndexed { faceIndex, face ->
                    if (faceIndex > 0 || rules.splitType.name == "Split") add(faceIdentityKey(rules, faceIndex))
                    addFaceKeys(face, "${rules.name}:face:$faceIndex")
                }
                rules.tokens.distinct().forEachIndexed { tokenIndex, script ->
                    val token = StaticData.instance().allTokens.getTokenRules(script) ?: return@forEachIndexed
                    add("token:${rules.name}:$tokenIndex:$script")
                    addFaceKeys(token.mainPart, "${rules.name}:token:$tokenIndex:$script")
                    add("${rules.name}:token-source:$tokenIndex:$script")
                }
            }
        }

        private fun tokenDefinitionKeys(script: String): List<String> {
            val token = StaticData.instance().allTokens.getTokenRules(script) ?: return emptyList()
            return buildList {
                add("token-script:$script")
                addFaceKeys(token.mainPart, "token-script:$script")
            }
        }

        private fun faceIdentityKey(
            rules: CardRules,
            index: Int,
        ): String = "face:${rules.name}:$index:${rules.allFaces[index].name}"

        private fun MutableList<String>.addFaceKeys(
            face: ICardFace,
            prefix: String,
        ) {
            var slot = 0

            fun addRows(rows: Iterable<String>) {
                rows.forEach { raw ->
                    add("$prefix:ability:${slot++}:$raw")
                    chapterNumbers(raw).forEach { add("$prefix:chapter:$it") }
                    val variables = face.variables.associate { it.key to it.value }
                    val effect = modalEffect(raw, variables)
                    effect["Choices"]?.split(',')?.forEachIndexed { index, variable ->
                        add("$prefix:mode:${slot - 1}:$index:$variable")
                    }
                }
            }
            addRows(definitionKeywords(face))
            addRows(face.abilities)
            addRows(face.triggers)
            addRows(face.staticAbilities)
            face.staticAbilities.forEach { raw ->
                continuousGrants(raw).forEach { variable ->
                    add("$prefix:granted-ability:$variable")
                }
            }
            val granted = resolutionGrantedAbilities(face) + effectGrantedAbilities(face) + grantedTraits(face).keys.map { it.first() }
            granted.forEach { variable -> add("$prefix:granted-ability:$variable") }
            grantedKeywordDeclarations(face).forEach { add("granted-keyword:$it") }
            addRows(face.replacements)
            emblemAbilityDefinitions(face).forEach { (variable, _) ->
                add("$prefix:emblem-ability:$variable")
            }
        }

        private fun abilityText(
            params: Map<String, String>,
            raw: String,
            composedText: String?,
        ): String {
            val description =
                params["SpellDescription"] ?: params["TriggerDescription"] ?: params["Description"] ?: composedText ?: raw
            return params["RoomName"]?.let { "$it — $description" } ?: description
        }

        private fun rowLocalization(
            raw: String,
            params: Map<String, String>,
            kind: SlotKind,
            mana: List<Pair<ManaColor, Int>>,
            composedText: String?,
        ): AbilityLocalization {
            val definition = if (kind == SlotKind.Keyword) keywordDefinition(raw) else null
            val text = definition?.let { declaredKeywordText(raw, it) } ?: abilityText(params, raw, composedText)
            if (kind == SlotKind.Mana) return manaLocalization(params, AbilityLocalization(text, mana))
            return AbilityLocalization(
                text = text,
                manaCost = mana,
                keyword = definition?.keyword?.toString(),
                declaration = raw.takeIf { kind == SlotKind.Keyword },
                loyaltyCost = printedLoyaltyCost(params),
                roomName = params["RoomName"],
                keywordTitle = definition?.let { keywordTitleWithoutManaCost(raw, it) },
            )
        }

        private fun printedLoyaltyCost(params: Map<String, String>): String? {
            val cost = params["Cost"] ?: return null
            if ("Planeswalker" !in params || "AB" !in params || "CostDesc" in params || "AlternateCost" in params) return null
            val part = Cost(cost, true).costParts.singleOrNull()?.takeIf { it.payCostFromSource() } ?: return null
            val sign =
                when {
                    part is CostPutCounter && part.counter.`is`(CounterEnumType.LOYALTY) -> "+"
                    part is CostRemoveCounter && part.counter?.`is`(CounterEnumType.LOYALTY) == true -> "−"
                    else -> return null
                }
            val amount = part.amount
            return when {
                amount == "0" -> "0"
                amount == "X" || part.convertAmount()?.let { it > 0 } == true -> sign + amount
                else -> null
            }
        }

        /** Keep the effect intact. Omit the cost when only part of it can be described. */
        private fun manaLocalization(
            params: Map<String, String>,
            effect: AbilityLocalization,
        ): AbilityLocalization {
            val cost = params["Cost"] ?: return effect
            if ("CostDesc" in params || "AlternateCost" in params) return effect
            val parts = Cost(cost, true).costParts
            val other = parts.filterNot { it is CostPartMana || it is CostTap }
            if (other.any { it !is CostPayLife && it !is CostDiscard && !(it is CostSacrifice && it.payCostFromSource()) }) {
                return effect
            }
            return effect.copy(
                tapsSource = parts.any { it is CostTap },
                otherActivationCost = other.takeIf { it.isNotEmpty() }?.joinToString(),
            )
        }

        private fun definitionKeywords(face: ICardFace): List<String> =
            if (face.type.isDungeon) {
                val variables = face.variables.associate { it.key to it.value }
                face.keywords
                    .filter {
                        it.startsWith(
                            "Dungeon:",
                        )
                    }.flatMap { it.substringAfter(':').split(',') }
                    .map { variables.getValue(it) }
            } else {
                face.keywords.toList()
            }

        /** Resolution-granted ability variables in name order, the order runtime identity resolves them in. */
        private fun resolutionGrantedAbilities(face: ICardFace): List<String> {
            val variables = face.variables.associate { it.key to it.value }
            return (face.abilities + variables.values)
                .flatMap { raw -> resolutionGrantedAbilityVariables(parseParams(raw)) }
                .filter { it in variables }
                .distinct()
                .sorted()
        }

        /** Ability variables granted only by statics the face does not print, because an effect creates them. */
        private fun effectGrantedAbilities(face: ICardFace): List<String> {
            val variables = face.variables.associate { it.key to it.value }
            val printed = face.staticAbilities.flatMap(::continuousGrants) + resolutionGrantedAbilities(face)
            return (variables.values.flatMap(::continuousGrants) - printed.toSet()).filter { it in variables }.distinct()
        }

        /**
         * Categories of the triggers, statics and replacements the face gives to cards, by the variables that script
         * each one. An ability with two events is several variables and one row, keyed by the first.
         */
        private fun grantedTraits(face: ICardFace): Map<List<String>, Int> {
            val variables = face.variables.associate { it.key to it.value }
            return (face.abilities + face.triggers + face.staticAbilities + variables.values)
                .flatMap { grantedTraitVariables(parseParams(it)).entries }
                .distinct()
                .groupBy { (variable, category) -> variables[variable]?.let { grantedTraitText(parseParams(it)) } to category }
                .filterKeys { (text, _) -> text != null }
                .entries
                .associate { (key, grants) -> grants.map { it.key } to key.second }
        }

        private fun continuousGrants(raw: String): List<String> = parseParams(raw)["AddAbility"]?.split(" & ").orEmpty()

        private fun grantedKeywordDeclarations(face: ICardFace): List<String> {
            val continuous = face.staticAbilities.flatMap { parseParams(it)["AddKeyword"]?.split(" & ").orEmpty() }
            val onResolution = (face.abilities + face.variables.map { it.value }).flatMap { resolutionGrantedKeywords(parseParams(it)) }
            return (continuous + onResolution).distinct()
        }

        private fun emblemAbilityDefinitions(face: ICardFace): List<Pair<String, Int>> {
            val variables = face.variables.associate { it.key to it.value }
            return (variables.values + face.abilities)
                .flatMap { raw ->
                    val params = parseParams(raw)
                    if ((params["DB"] ?: params["AB"]) != "Effect" || params["Name"]?.startsWith("Emblem") != true) {
                        emptyList()
                    } else {
                        emblemAbilityVariables(params::get).filter { it.first in variables }
                    }
                }.distinct()
        }

        /**
         * Follow named modal effects without treating card/player validity filters as option handles.
         * A `Chapter` keyword row owns its chapters' effects; it takes the first chapter that offers modes,
         * since a card registers one modal option list.
         */
        private fun modalEffect(
            raw: String,
            variables: Map<String, String>,
        ): Map<String, String> {
            if (raw.startsWith("Chapter:")) {
                return raw
                    .split(':')
                    .getOrNull(2)
                    ?.split(',')
                    ?.map(String::trim)
                    ?.distinct()
                    ?.firstNotNullOfOrNull { variable ->
                        variables[variable]?.let { modalEffect(it, variables).takeIf(Map<String, String>::isNotEmpty) }
                    }.orEmpty()
            }
            return reachableEffect(
                rootEffect(raw, variables),
                variables,
                ends = { it.containsKey("Choices") },
                matches = { it.containsKey("Choices") && (it["DB"] ?: it["AB"] ?: it["SP"]) in MODAL_EFFECTS },
            ).orEmpty()
        }

        /**
         * True for a row that makes a choice its permanent remembers: an enters replacement or another
         * replacement whose effect chooses a creature type or color, such as "As this enters, choose a
         * color". An activated or triggered ability's choice is not remembered this way.
         */
        private fun remembersChoice(
            raw: String,
            variables: Map<String, String>,
        ): Boolean =
            (raw.startsWith("ETBReplacement:") || parseParams(raw).containsKey("Event")) &&
                reachableEffect(rootEffect(raw, variables), variables, matches = { it["DB"] in REMEMBERED_CHOICE_EFFECTS }) != null

        /** A row's own parameters, or for an `ETBReplacement:<layer>:<variable>` keyword the effect it runs. */
        private fun rootEffect(
            raw: String,
            variables: Map<String, String>,
        ): Map<String, String> =
            raw
                .takeIf { it.startsWith("ETBReplacement:") }
                ?.split(':')
                ?.getOrNull(2)
                ?.let(variables::get)
                ?.let(::parseParams)
                ?: parseParams(raw)

        /**
         * Depth-first over the references Forge resolves as part of this effect, in [CHAINED_EFFECT_KEYS]
         * order: the first effect [matches] accepts. The search does not continue past an effect [ends] accepts.
         */
        private fun reachableEffect(
            effect: Map<String, String>,
            variables: Map<String, String>,
            ends: (Map<String, String>) -> Boolean = { false },
            matches: (Map<String, String>) -> Boolean,
            visited: MutableSet<String> = mutableSetOf(),
        ): Map<String, String>? {
            if (matches(effect)) return effect
            if (ends(effect)) return null
            return CHAINED_EFFECT_KEYS.firstNotNullOfOrNull { key ->
                val variable = effect[key]?.takeIf(visited::add) ?: return@firstNotNullOfOrNull null
                variables[variable]?.let { reachableEffect(parseParams(it), variables, ends, matches, visited) }
            }
        }

        private val MODAL_EFFECTS = setOf("Charm", "GenericChoice", "VillainousChoice", "Vote")
        private val REMEMBERED_CHOICE_EFFECTS = setOf("ChooseType", "ChooseColor", "NameCard")

        /**
         * Effect parameters naming a subability that resolves within the same effect: execution, triggers and
         * replacements, repetition bodies (`Repeat`, `RepeatEach`), conditional branches, then the follow-up chain.
         */
        private val CHAINED_EFFECT_KEYS =
            listOf("Execute", "AddTrigger", "ReplaceWith", "RepeatSubAbility", "TrueSubAbility", "FalseSubAbility", "SubAbility")

        private fun definitionVersion(names: List<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")

            fun frame(value: ByteArray) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value.size).array())
                digest.update(value)
            }
            frame(ForgeCatalogIndex.IDENTITY_SCHEME.toByteArray())
            names.forEach { frame(it.toByteArray()) }
            listOf(ForgeConstants.CARD_DATA_DIR, ForgeConstants.TOKEN_DATA_DIR)
                .map(Paths::get)
                .forEach { root ->
                    require(Files.isDirectory(root)) { "Forge definition directory is unavailable: $root" }
                    frame(root.fileName.toString().toByteArray())
                    Files.walk(root).use { paths ->
                        paths.filter(Files::isRegularFile).sorted().forEach { path ->
                            frame(root.relativize(path).toString().toByteArray())
                            frame(Files.readAllBytes(path))
                        }
                    }
                }
            return HexFormat.of().formatHex(digest.digest())
        }
    }

    @Synchronized
    override fun findGrpIdByName(name: String): Int? {
        val catalogIndex = cardIndexByName[name] ?: return findSecondaryGrpIdByName(name)
        rows.findByGrpId(CARD_BASE + catalogIndex)?.let { return it.grpId }
        if (!loading.add(name)) return null
        try {
            val data = StaticData.instance()
            val paper =
                if (name in PreviewSchemes.names) {
                    PreviewSchemes.card(name)
                } else {
                    data.commonCards.getCard(name) ?: run {
                        data.attemptToLoadCard(name)
                        data.commonCards.getCard(name)
                    } ?: return null
                }
            registerRules(paper.rules, cardIndexByName[paper.rules.name] ?: catalogIndex)
            return rows.findGrpIdByName(name)
        } finally {
            loading.remove(name)
        }
    }

    /**
     * A face name resolves to its face identity, or to the parent where faces
     * share it. A flavor name resolves like the name it replaces.
     */
    private fun findSecondaryGrpIdByName(name: String): Int? {
        val alias =
            when (val aliases = faceAliases[name]) {
                null -> {
                    val (parentName, flavor) = flavorsByName[name] ?: return null
                    flavorFaceAlias(parentName, flavor) ?: return findGrpIdByName(parentName)
                }
                else -> aliases.singleOrNull() ?: return null
            }
        val parentId = findGrpIdByName(alias.parentName) ?: return null
        return if (alias.canonicalizeToParent) parentId else catalogIdentityIds[alias.identityKey]
    }

    /**
     * A name as written, then with exporter multi-face separators, then compared
     * by letters and digits: typed or pasted names drop accents, apostrophes,
     * commas and inner quotes, or swap in other dashes and spaces. Last, as
     * several names of one card.
     */
    @Synchronized
    override fun findDeckGrpIdByName(name: String): Int? =
        deckParentName(name)?.let { findGrpIdByName(it) }
            ?: canonicalMultiFaceName(name)?.let { deckParentName(it) }?.let { findGrpIdByName(it) }
            ?: looseDeckNames.parentName(name)?.let { findGrpIdByName(it) }
            ?: sharedParentName(name) { deckParentName(it) ?: looseDeckNames.parentName(it) }?.let { findGrpIdByName(it) }

    /**
     * The catalog name a deck entry's name identifies. Faces, combined
     * `A // B` names and single-face aliases all map to their deck-legal
     * parent.
     */
    private fun deckParentName(name: String): String? {
        val key = lookupKey(name)
        return primaryNamesByLookup[key]?.singleOrNull()
            ?: faceAliasesByLookup[key]?.map(FaceAlias::parentName)?.distinct()?.singleOrNull()
            ?: combinedParentsByLookup[key]?.distinct()?.singleOrNull()
            ?: flavorParentsByLookup[key]
            ?: StaticData
                .instance()
                .commonCards
                .getUniqueByName(name)
                ?.rules
                ?.name
    }

    @Synchronized
    override fun findPrintingGrpId(
        name: String,
        setCode: String,
        collectorNumber: String,
    ): Int? = findDeckGrpIdByName(name)?.let { printings.find(it, setCode, collectorNumber) }

    // A set alone cannot distinguish a set's variants.
    override fun findDeckGrpIdByNameAndSet(
        name: String,
        setCode: String,
    ): Int? = findDeckGrpIdByName(name)

    @Synchronized
    override fun findNamesByGrpId(grpId: Int): List<String> {
        val parentName = primaryNameById[printings.definition(grpId)] ?: return super.findNamesByGrpId(grpId)
        return buildList {
            add(parentName)
            addAll(faceAliasesByParent[parentName].orEmpty().map(FaceAlias::name))
            combinedNamesByParent[parentName]?.let(::add)
            addAll(flavorNamesByParent[parentName].orEmpty().map(FlavorName::name))
        }.distinct()
    }

    private fun registerRules(
        rules: CardRules,
        catalogIndex: Int,
    ) {
        val faces = rules.allFaces
        val parentId = CARD_BASE + catalogIndex
        val hasCombinedParent = rules.splitType.name == "Split"
        val faceIds =
            faces.indices.map {
                if (it == 0 && !hasCombinedParent) {
                    parentId
                } else {
                    identityId("face:${rules.name}:$it:${faces[it].name}")
                }
            }
        faces.forEachIndexed { index, face ->
            claim(
                faceIds[index],
                if (index == 0 && !hasCombinedParent) "card:${rules.name}" else "face:${rules.name}:$index:${face.name}",
            )
            val linkedType =
                if (rules.splitType.name == "Adventure") {
                    if (index == 0) {
                        8
                    } else {
                        7
                    }
                } else {
                    0
                }
            registerFace(face, faceIds[index], faceIds.filter { it != faceIds[index] }, linkedType, "${rules.name}:face:$index")
        }
        if (hasCombinedParent) registerCombinedParent(rules, parentId, faceIds)
        rows.register(parentId, rules.name)

        val tokenIds =
            rules.tokens
                .distinct()
                .mapIndexedNotNull { index, script ->
                    val token = StaticData.instance().allTokens.getTokenRules(script) ?: return@mapIndexedNotNull null
                    val tokenId = identityId("token:${rules.name}:$index:$script")
                    registerFace(
                        token.mainPart,
                        tokenId,
                        emptyList(),
                        0,
                        "${rules.name}:token:$index:$script",
                    )
                    tokenScripts[tokenId] = script
                    val tokenName = token.mainPart.name
                    tokens.getOrPut(tokenName) { mutableSetOf() }.add(tokenId)
                    tokens.getOrPut(tokenName.removeSuffix(" Token")) { mutableSetOf() }.add(tokenId)
                    identityId("${rules.name}:token-source:$index:$script") to tokenId
                }.toMap()
        val namedIds =
            buildList {
                add(parentId to rules.name)
                faces.forEachIndexed { index, face -> add(faceIds[index] to face.name) }
            }.distinctBy { it.first }
        namedIds.forEach { (id, name) ->
            val row = requireNotNull(rows.findByGrpId(id))
            rows.registerData(row.copy(tokenGrpIds = tokenIds), name)
        }
        rows.register(parentId, rules.name)
    }

    private fun registerCombinedParent(
        rules: CardRules,
        parentId: Int,
        faceIds: List<Int>,
    ) {
        claim(parentId, "card:${rules.name}")
        val faceRows = faceIds.map { requireNotNull(rows.findByGrpId(it)) }
        val typeNames = rules.type.coreTypes.map { it.name }
        val subtypeNames = rules.type.subtypes.toList()
        val abilities = faceRows.flatMap { it.abilityIds }
        val kinds = faceRows.flatMap { it.abilityKinds }
        val categories = faceRows.flatMap { it.abilityCategories }
        val grantedTraits = faceRows.flatMap { it.grantedTraitIds.entries }.associate { it.toPair() }
        rows.registerData(
            CardData(
                grpId = parentId,
                titleId = parentId,
                power = rules.power.orEmpty(),
                toughness = rules.toughness.orEmpty(),
                colors =
                    listOf(
                        1 to rules.color.hasWhite(),
                        2 to rules.color.hasBlue(),
                        3 to rules.color.hasBlack(),
                        4 to rules.color.hasRed(),
                        5 to rules.color.hasGreen(),
                    ).filter { it.second }.map { it.first },
                types = enums(typeNames, CardType.values().filter { it.name != "UNRECOGNIZED" }.map { it.name to it.number }),
                subtypes = enums(subtypeNames, SubType.values().filter { it.name != "UNRECOGNIZED" }.map { it.name to it.number }),
                supertypes =
                    enums(
                        rules.type.supertypes.map { it.name },
                        SuperType.values().filter { it.name != "UNRECOGNIZED" }.map { it.name to it.number },
                    ),
                abilityIds = abilities,
                hiddenAbilityIds = grantedTraits.values.distinct().map { it to it },
                abilityKinds = kinds,
                abilityCategories = categories,
                manaCost = ManaColorMapping.deriveManaCost(rules.manaCost),
                linkedFaceGrpIds = faceIds,
                typeNames = typeNames,
                subtypeNames = subtypeNames,
                keywordNames = faceRows.flatMap { it.keywordNames }.distinct(),
                grantedKeywordAbilityIds = faceRows.flatMap { it.grantedKeywordAbilityIds.entries }.associate { it.toPair() },
                grantedTraitIds = grantedTraits,
            ),
            rules.name,
        )
    }

    private fun keywordBase(keyword: String): Int = keywordBases[normalize(keyword.substringBefore(':'))] ?: 0

    /** Suspend's parameters are `count:cost`; other keyword costs lead. */
    private fun keywordCost(parts: List<String>): String = parts.getOrElse(if (parts.first() == "Suspend") 2 else 1) { "" }

    /** Registers [chapter]'s trigger row, reading as its printed chapter paragraph, else the chapter effect's description. */
    private fun registerChapterRow(
        face: ICardFace,
        keyword: String,
        chapter: Int,
        identityPrefix: String,
    ): Int {
        val id = identityId("$identityPrefix:chapter:$chapter")
        val text =
            chapterText(face.oracleText.orEmpty(), chapter)
                ?: chapterVariable(keyword, chapter)
                    ?.let { name -> face.variables.firstOrNull { it.key == name }?.value }
                    ?.let(::parseParams)
                    ?.get("SpellDescription")
        rows.registerAbilityInfo(id, AbilityInfo(CHAPTER_BASE_ID, emptyList(), 2, 0))
        rows.registerAbilityLocalization(id, AbilityLocalization(text ?: keyword))
        return id
    }

    private fun staticCategory(raw: String): Int {
        val params = parseParams(raw)
        return when {
            params["Mode"] == "AlternativeCost" -> 8
            params["Mode"] == "OptionalCost" && params["ValidCard"] == "Card.Self" -> ADDITIONAL_COST_ABILITY_CATEGORY
            else -> 3
        }
    }

    private fun registerFace(
        face: ICardFace,
        cardId: Int,
        linked: List<Int>,
        linkedType: Int,
        identityPrefix: String,
    ) {
        val abilities = mutableListOf<Pair<Int, Int>>()
        val hiddenAbilities = mutableListOf<Pair<Int, Int>>()
        val kinds = mutableListOf<SlotKind>()
        val categories = mutableListOf<Int>()
        val variables = face.variables.associate { it.key to it.value }

        var semanticSlot = 0

        fun addRow(
            raw: String,
            category: Int,
            kind: SlotKind,
            base: Int = 0,
            cost: String = "",
        ): Int {
            val keySlot = semanticSlot++
            val key = "$identityPrefix:ability:$keySlot:$raw"
            val id = identityId(key)
            markChoiceAbility(id, raw, variables)
            val mana = manaTokensToPairs(cost.split(Regex("\\s+")))
            abilities += id to id
            kinds += kind
            categories += category
            rows.registerAbilityInfo(id, AbilityInfo(base, mana, category, if (kind == SlotKind.Mana) 1 else 0))
            val parsed = parseParams(raw)
            val composedText =
                openingHandText(raw, kind, variables)
                    ?: charmAbilityText(parsed, face.keywords.toList()) { variables[it]?.let(::parseParams) }
                    ?: composedAbilityText(parsed, variables, face.oracleText.orEmpty(), forgeAbilityTexts[key])
            rows.registerAbilityLocalization(id, rowLocalization(raw, parsed, kind, mana, composedText))
            val effect = modalEffect(raw, variables)
            effect["Choices"]
                ?.split(",")
                ?.mapIndexed { index, variable ->
                    val child = identityId("$identityPrefix:mode:$keySlot:$index:$variable")
                    val mode = variables[variable.trim()]?.let(::parseParams).orEmpty()
                    val description = mode["SpellDescription"] ?: variable
                    val title = mode["PrecostDesc"]?.takeIf { "ModeCost" in mode && it.isNotBlank() }
                    rows.registerAbilityLocalization(child, AbilityLocalization(description, modeTitle = title))
                    child
                }?.let { rows.registerModalOptions(cardId, ModalAbilityInfo(id, it)) }
            return id
        }

        /**
         * One trigger row per chapter a `Chapter` keyword declares, in chapter order. The keyword row stays for
         * binding; the chapter triggers then move to these rows ([leyline.game.state.TriggerRows.chapters]).
         * A face declares at most one `Chapter` keyword.
         */
        fun addChapterRows(keyword: String) {
            val ids = chapterNumbers(keyword).map { chapter -> registerChapterRow(face, keyword, chapter, identityPrefix) }
            abilities += ids.map { it to it }
            kinds += ids.map { SlotKind.Intrinsic }
            categories += ids.map { 2 }
        }

        definitionKeywords(face).forEach { keyword ->
            if (face.type.isDungeon) {
                addRow(keyword, 2, SlotKind.Intrinsic)
                return@forEach
            }
            addRow(keyword, categoryOf(keyword), SlotKind.Keyword, keywordBase(keyword), keywordCost(keyword.split(":")))
            addChapterRows(keyword)
        }
        face.abilities.forEach { raw ->
            val parsed = parseParams(raw)
            val activated = parsed.containsKey("AB")
            val mana = parsed["AB"] in listOf("Mana", "ManaReflected") && !parsed.containsKey("Planeswalker")
            addRow(
                raw,
                if (activated) 1 else 4,
                if (mana) {
                    SlotKind.Mana
                } else if (activated) {
                    SlotKind.Activated
                } else {
                    SlotKind.Intrinsic
                },
                base = parsed["PrecostDesc"]?.let { keywordBases[normalize(it)] } ?: 0,
                cost = parsed["Cost"].orEmpty(),
            )
        }
        face.triggers.forEach { raw -> addRow(raw, 2, SlotKind.Intrinsic) }
        face.staticAbilities.forEach { raw ->
            addRow(raw, staticCategory(raw), SlotKind.Intrinsic)
            continuousGrants(raw).mapNotNullTo(hiddenAbilities) { registerGrantedAbility(face.name, identityPrefix, it, variables) }
        }
        resolutionGrantedAbilities(face).mapNotNullTo(hiddenAbilities) { registerGrantedAbility(face.name, identityPrefix, it, variables) }
        val effectGranted =
            effectGrantedAbilities(face)
                .associateWith { checkNotNull(registerGrantedAbility(face.name, identityPrefix, it, variables)) }
        hiddenAbilities += effectGranted.values
        val grantedTraits = registerGrantedTraits(face, identityPrefix, variables)
        face.replacements.forEach { raw -> addRow(raw, 3, SlotKind.Intrinsic) }
        val emblemAbilityIds = registerEmblemAbilities(face, identityPrefix, variables)
        if (face.type.isBasicLand) {
            BasicLandAbilities.byForgeSubtypeNames(face.type.subtypes)?.let { id ->
                abilities += id to id
                kinds += SlotKind.Mana
                categories += 1
            }
        }
        val colors =
            listOf(
                1 to face.color.hasWhite(),
                2 to face.color.hasBlue(),
                3 to face.color.hasBlack(),
                4 to face.color.hasRed(),
                5 to face.color.hasGreen(),
            ).filter { it.second }
                .map { it.first }
        val typeNames = face.type.coreTypes.map { it.name }
        val subtypeNames = face.type.subtypes.toList()
        rows.registerData(
            CardData(
                grpId = cardId,
                titleId = cardId,
                power = face.power.orEmpty(),
                toughness = face.toughness.orEmpty(),
                colors = colors,
                types = enums(typeNames, CardType.values().filter { it.name != "UNRECOGNIZED" }.map { it.name to it.number }),
                subtypes = enums(subtypeNames, SubType.values().filter { it.name != "UNRECOGNIZED" }.map { it.name to it.number }),
                supertypes =
                    enums(
                        face.type.supertypes.map { it.name },
                        SuperType.values().filter { it.name != "UNRECOGNIZED" }.map {
                            it.name to
                                it.number
                        },
                    ),
                abilityIds = abilities,
                hiddenAbilityIds = (hiddenAbilities + (grantedTraits.values + emblemAbilityIds.values).map { it to it }).distinct(),
                abilityKinds = kinds,
                abilityCategories = categories,
                manaCost = ManaColorMapping.deriveManaCost(face.manaCost),
                linkedFaceType = linkedType,
                linkedFaceGrpIds = linked,
                typeNames = typeNames,
                subtypeNames = subtypeNames,
                keywordNames = face.keywords.map { it.substringBefore(':').replace('_', ' ') },
                grantedKeywordAbilityIds = grantedKeywordRows(face, cardId),
                effectGrantedAbilityIds = effectGranted.mapValues { it.value.first },
                grantedTraitIds = grantedTraits,
                emblemAbilityIds = emblemAbilityIds,
            ),
            face.name,
        )
    }

    private fun grantedKeywordRows(
        face: ICardFace,
        cardId: Int,
    ): Map<String, Int> =
        grantedKeywordDeclarations(face)
            .mapNotNull { keyword -> findGrantedKeywordAbilityGrpId(cardId, keyword)?.let { keyword to it } }
            .toMap()

    private fun registerEmblemAbilities(
        face: ICardFace,
        identityPrefix: String,
        variables: Map<String, String>,
    ): Map<String, Int> =
        emblemAbilityDefinitions(face).associate { (variable, category) ->
            val id = identityId("$identityPrefix:emblem-ability:$variable")
            val parsed = parseParams(variables.getValue(variable))
            val text = parsed["SpellDescription"] ?: parsed["TriggerDescription"] ?: parsed["Description"] ?: variable
            rows.registerAbilityInfo(id, AbilityInfo(0, emptyList(), category))
            rows.registerAbilityLocalization(id, AbilityLocalization(text))
            variable to id
        }

    private fun registerGrantedAbility(
        granter: String,
        identityPrefix: String,
        variable: String,
        variables: Map<String, String>,
    ): Pair<Int, Int>? {
        val script = variables[variable] ?: return null
        val granted = parseParams(script)
        val id = identityId("$identityPrefix:granted-ability:$variable")
        val mana = granted["AB"] in listOf("Mana", "ManaReflected")
        rows.registerAbilityInfo(id, AbilityInfo(0, emptyList(), 1, if (mana) 1 else 0))
        val effect =
            AbilityLocalization(
                granted["SpellDescription"]?.let { recipientText(it, granter) } ?: script,
                loyaltyCost = printedLoyaltyCost(granted),
            )
        rows.registerAbilityLocalization(id, if (mana) manaLocalization(granted, effect) else effect)
        return id to id
    }

    private fun registerGrantedTraits(
        face: ICardFace,
        identityPrefix: String,
        variables: Map<String, String>,
    ): Map<Map<String, String>, Int> =
        grantedTraits(face)
            .flatMap { (grants, category) ->
                val scripts = grants.map(variables::getValue)
                val id = identityId("$identityPrefix:granted-ability:${grants.first()}")
                rows.registerAbilityInfo(id, AbilityInfo(0, emptyList(), category))
                val text = checkNotNull(grantedTraitText(parseParams(scripts.first())))
                rows.registerAbilityLocalization(id, AbilityLocalization(recipientText(text, face.name)))
                scripts.map { forgeParams(it) to id }
            }.toMap()

    /** Forge's text placeholders in an ability that [granter] gives away: the card that has the ability, and [granter]. */
    private fun recipientText(
        text: String,
        granter: String,
    ): String =
        text
            .replace("CARDNAME", "this permanent")
            .replace("ORIGINALHOST", granter)
            .replaceFirstChar(Char::uppercase)

    private fun identityId(key: String): Int =
        requireNotNull(catalogIdentityIds[key]) {
            "Missing catalog identity: $key"
        }.also { claim(it, key) }

    private fun claim(
        id: Int,
        key: String,
    ) {
        val previous = identityKeys.putIfAbsent(id, key)
        check(previous == null || previous == key) { "Card identity collision: $previous and $key" }
    }

    private fun enums(
        names: List<String>,
        values: List<Pair<String, Int>>,
    ): List<Int> = names.mapNotNull { name -> values.firstOrNull { normalize(it.first.substringBefore('_')) == normalize(name) }?.second }

    @Synchronized
    override fun findByGrpId(grpId: Int): CardData? {
        printings.data(grpId)?.let { return it }
        rows.findByGrpId(grpId)?.let { return it }
        primaryNameById[grpId]?.let(::findGrpIdByName)
        faceAliasById[grpId]?.let { findGrpIdByName(it.parentName) }
        return rows.findByGrpId(grpId)
    }

    @Synchronized
    override fun findNameByGrpId(grpId: Int): String? {
        val id = printings.definition(grpId)
        return rows.findNameByGrpId(id) ?: primaryNameById[id] ?: faceAliasById[id]?.name
    }

    @Synchronized
    override fun findGrpIdByNameAnyFace(name: String): Int? {
        if (name in cardIndexByName) return findGrpIdByName(name)
        val alias =
            faceAliases[name]?.singleOrNull()
                ?: flavorsByName[name]?.let { (parentName, flavor) -> flavorFaceAlias(parentName, flavor) }
                ?: return findGrpIdByName(name)
        findGrpIdByName(alias.parentName) ?: return null
        return catalogIdentityIds[alias.identityKey]
    }

    /** The secondary face a flavor name renames, so it resolves like that face's own name. */
    private fun flavorFaceAlias(
        parentName: String,
        flavor: FlavorName,
    ): FaceAlias? = flavor.faceName?.let { face -> faceAliasesByParent[parentName]?.singleOrNull { it.name == face } }

    @Synchronized
    override fun findTokenGrpIdByName(name: String): Int? = (tokens[name] ?: tokens[name.removeSuffix(" Token")])?.singleOrNull()

    @Synchronized
    override fun findTokenGrpIdByScript(script: String): Int? {
        val id = catalogIdentityIds["token-script:$script"] ?: return null
        rows.findByGrpId(id)?.let { return id }
        val token = StaticData.instance().allTokens.getTokenRules(script) ?: return null
        registerFace(token.mainPart, id, emptyList(), 0, "token-script:$script")
        claim(id, "token-script:$script")
        tokenScripts[id] = script
        val name = token.mainPart.name
        tokens.getOrPut(name) { mutableSetOf() }.add(id)
        tokens.getOrPut(name.removeSuffix(" Token")) { mutableSetOf() }.add(id)
        return id
    }

    @Synchronized
    override fun findTokenScript(grpId: Int): String? = tokenScripts[grpId]

    override fun findAllGrpIds(): List<Int> = primaryIds.toList()

    @Synchronized
    override fun lookupModalOptions(cardGrpId: Int): ModalAbilityInfo? = rows.lookupModalOptions(printings.definition(cardGrpId))

    @Synchronized
    override fun findGrantedKeywordAbilityGrpId(
        sourceGrpId: Int,
        keyword: String,
    ): Int? {
        val id = catalogIdentityIds["granted-keyword:$keyword"] ?: return null
        if (rows.findAbilityLocalization(id) != null) return id
        val localization = localizeGrantedKeyword(keyword) ?: return null
        val base = keywordBase(keyword)
        rows.registerAbilityInfo(id, AbilityInfo(base, localization.manaCost, if (base == 0) 0 else 8, 0))
        rows.registerAbilityLocalization(id, localization)
        return id
    }

    @Synchronized
    override fun findAbilityInfo(abilityGrpId: Int): AbilityInfo? = rows.findAbilityInfo(abilityGrpId)

    private fun markChoiceAbility(
        id: Int,
        raw: String,
        variables: Map<String, String>,
    ) {
        if (remembersChoice(raw, variables)) choiceAbilityIds += id
    }

    /** Forge's statics are never the choosing ability, so no static stands in for it. */
    override fun findChoiceAbilityGrpId(
        data: CardData,
        requireEntryChoice: Boolean,
    ): Int? = data.abilityIds.firstOrNull { (id, _) -> id in choiceAbilityIds }?.first

    @Synchronized
    override fun findAbilityLocalization(abilityGrpId: Int): AbilityLocalization? = rows.findAbilityLocalization(abilityGrpId)
}

private val MULTI_FACE_SEPARATOR_REGEX = Regex("""\s*//?\s*""")
private val ELLIPSIS_REGEX = Regex("""\s*\.(?:\s*\.)+""")

/**
 * Case-insensitive name key. Curly apostrophes match straight ones, and an
 * ellipsis matches however it is spaced or typed, so `Welcome to...` finds
 * `Welcome to . . .`.
 */
private fun lookupKey(name: String): String =
    name
        .lowercase()
        .replace('\u2019', '\'')
        .replace("\u2026", "...")
        .replace(ELLIPSIS_REGEX, "...")

/**
 * Exports write a multi-face card's name with `A/B`, `A//B` or `A / B`;
 * the catalog stores `A // B`. Only consulted after the name as written
 * misses, so a card whose printed name contains `/` keeps its own lookup.
 */
private fun canonicalMultiFaceName(name: String): String? {
    if ('/' !in name) return null
    return MULTI_FACE_SEPARATOR_REGEX.replace(name, " // ").trim().takeIf { it != name }
}

/**
 * The one deck parent that every `/` or `//` separated name identifies. A
 * reversible printing has a one-faced card on each side, so no combined name
 * covers the names that exports join for it.
 */
private fun sharedParentName(
    name: String,
    parent: (String) -> String?,
): String? {
    val names = name.split(MULTI_FACE_SEPARATOR_REGEX)
    if (names.size < 2 || names.any(String::isEmpty)) return null
    return names.map(parent).distinct().singleOrNull()
}

private fun normalize(value: String): String = value.lowercase().filter(Char::isLetterOrDigit)

internal fun parseParams(raw: String): Map<String, String> =
    raw
        .split('|')
        .mapNotNull {
            val parts = it.split('$', limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
        }.toMap()
