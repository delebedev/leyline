---
summary: "Implementation map: Leyline owner, status and known exceptions for each protocol entity, plus the shapes Leyline defines itself."
read_when:
  - "checking whether Leyline meets a protocol page's Contract today"
  - "reviewing emission that differs from a protocol page"
  - "adding or changing a Contract statement or a Leyline protocol owner"
---
# Implementation map

This page records how Leyline meets the [protocol reference](README.md). It is
the only place protocol pages' Leyline status appears. One row per entity names
its owner and status. Exceptions list only the statements or branches where
Leyline does something other than the page describes. Everything not listed as
an exception is intended to hold.

Proof coverage is not stored here. `just docs-lint` computes it from
`protocol:` citations in tests and conformance contracts. Statements no proof
cites yet are listed in `uncovered.txt`.

## Status vocabulary

Entity status:

| Status | Meaning |
|---|---|
| `implemented` | Leyline emits or accepts every branch with Contract statements, with no exceptions. |
| `partial` | Leyline implements the entity; at least one exception applies. |
| `compat-only` | Leyline uses the entity only through Leyline-defined shapes or deliberate alternatives. |
| `absent` | Leyline never emits or accepts the entity. |

Exception kinds:

| Kind | Meaning |
|---|---|
| `diverges` | Leyline emits or accepts something the Contract does not allow. A defect. |
| `compat` | A deliberate alternative: Leyline takes a different shape to keep play working where the contract is unknown or cannot be met. Not a defect; reviewers do not report it. |
| `absent` | Leyline never produces the branch or statement. A gap, not a wrong shape. |

## Entities

Rows are grouped by family and sorted by entity name.

### Model and stream

| Entity | Owner | Status |
|---|---|---|
| [AnnotationOrdering](stream/annotation-ordering.md) | `OrderRules`, `ObjectIdChangedFirstRule`, `SameCardIncrementalRule`, `ResolutionLifecycleRule`, `ResolveTransferOrderingRule`, `PhaseOrStepFirstRule`, `DamageLifetimeRule`, `SourceSacrificeCostRule`, `AnnotationPipeline`, `ZoneTransferDetector` | `partial` |
| [Enums](model/enums.md) | `PlayerMapper.mapPhase`, `PlayerMapper.mapStep`, `AnnotationBuilder.userActionTaken` | `implemented` |
| [IdentityAndZones](model/identity-and-zones.md) | `ZoneIds`, `ZoneMapper`, `StateZoneProjection`, `ZoneHandoffProjection`, `StateMapper`, `StateProjectionCompiler` | `partial` |
| [Messages](stream/messages.md) | `InvariantChecker`, `RecipientStateChain`, `BundleBuilder`, `GsmBuilder`, `PhaseSnapshot`, `StateMapper`, `LifecycleMessageMaterializer`, `MatchLifecycleRuntime`, `SettledPromptOwner`, `MatchConnection` | `partial` |
| [Priority](stream/priority.md) | `PriorityPolicyRuntime`, `OwnStackPriority`, `StepPriority`, `PriorityLoopCoordinator`, `PriorityActionCandidates.hasLegalNonManaAction`, `MatchCutCoordinator`, `MatchActionWindowRuntime` | `partial` |
| [Timers](stream/timers.md) | `SeatClock`, `TurnTime`, `MatchClocks`, `RecipientTimers`, `PlayerMapper.buildTimers` | `partial` |

### Objects

| Entity | Owner | Status |
|---|---|---|
| [Ability](object_types/Ability.md) | `AbilityRegistry` (copied face's ability slots), `ObjectMapper.buildAbilityObject`, `ZoneMapper.addStackAbilitiesFromSnapshot`, `ZoneTransferDetector.detectStackAbilityAppearances` | `partial` |
| [Adventure](object_types/Adventure.md) | `LinkedFaceCompanionProjector`, `ObjectMapper.buildLinkedFaceObject` | `implemented` |
| [Boon](object_types/Boon.md) | — | `absent` |
| [Card](object_types/Card.md) | `DeckPrintings` (submitted printing per starting card), `GrpIdResolver` (active face), `SnapshotCapture` (live colors, subtypes, type-derived mana and catalog titles for overwritten names), `ObjectMapper.buildFromSnapshot`, `LinkedFaceCompanionProjector`, `CardProtoBuilder`, `StateMapper.retainCombatDefenders` | `implemented` |
| [DisturbBack](object_types/DisturbBack.md) | `ZoneMapper.addDisturbBackObject`, `ObjectMapper.buildDisturbBackObject`, `StateMapper` | `partial` |
| [Emblem](object_types/Emblem.md) | `ObjectMapper.buildFromSnapshot`, `EmblemSnapshot`, `ForgeCardRepository` | `implemented` |
| [MDFCBack](object_types/MDFCBack.md) | `LinkedFaceCompanionProjector` | `absent` |
| [Omen](object_types/Omen.md) | `LinkedFaceCompanionProjector`, `ObjectMapper.buildLinkedFaceObject` | `implemented` |
| [RevealedCard](object_types/RevealedCard.md) | `ObjectMapper.buildRevealedCardProxy`, `RevealStateContributor`, `StateMapper.recipientScopedReveals` (viewer and surviving recipients), `ZoneTransferDetector` (view changes do not move cards) | `partial` |
| [RoomLeft](object_types/RoomLeft.md) | `LinkedFaceCompanionProjector` | `absent` |
| [RoomRight](object_types/RoomRight.md) | `LinkedFaceCompanionProjector` | `absent` |
| [SplitLeft](object_types/SplitLeft.md) | `LinkedFaceCompanionProjector` | `absent` |
| [SplitRight](object_types/SplitRight.md) | `LinkedFaceCompanionProjector` | `absent` |
| [Token](object_types/Token.md) | `GrpIdResolver` (copied definition, including renamed copies), `SnapshotCapture` (live type line, including types chosen at creation), `ObjectMapper.buildFromSnapshot`, `AnnotationBuilder.tokenCreated`, `AnnotationBuilder.tokenDeleted` | `implemented` |
| [TriggerHolder](object_types/TriggerHolder.md) | `ObjectMapper.buildTriggerHolderObject`, `StateMapper` | `implemented` |

For an emblem made by a granted ability, `EmblemSnapshot` uses the creating
ability's definition card for `objectSourceGrpId` and the execution host for
`parentId`. The Forge catalog binds the emblem's ability variables separately
from the hidden activation rows used by `AbilityRegistry`. This mapping
preserves the grant, action and stack rows when the same card defines both the
activation and the emblem's own abilities.

### Actions

| Entity | Owner | Status |
|---|---|---|
| [Activate](actions/Activate.md) | `ActionMapper.forbiddenBy` (public static restrictions), `ActivatedActionEmitter`, `ActionMapper`, `RuntimeActionWindow.resolveOfferedSelection` (reply binding) | `partial` |
| [Activate_Mana](actions/Activate_Mana.md) | `AbilityRegistry.resolveActivated`, `ActionMapper.forbiddenBy` (public static restrictions), `ActivatedActionEmitter`, `ManaSourcePaymentMaterializer`, `ActionPerformer`, `TransferAnnotations` (bracket, cost sacrifices) | `partial` |
| [Cast](actions/Cast.md) | `ActionMapper.classifyHandCasts`, `ActionMapper.buildProhibitedHandCast`, `ActionMapper.buildZoneCastAction`, `AdditionalCostChoices`, `CastDisplayCost`, `CastRails`, `CastingTimeOptionsBuilder`, `MatchActionWindowRuntime.claimPriority`, `SplitCastActions` (linked faces of the selected printing) | `partial` |
| [CastAdventure](actions/CastAdventure.md) | `ActionMapper.buildAdventureAction`, `TransferAnnotations.castSpellEventAnnotations` | `partial` |
| [CastOmen](actions/CastOmen.md) | `ActionMapper.buildOmenAction`, `TransferAnnotations.castSpellEventAnnotations` | `partial` |
| [CastRight](actions/CastRight.md) | `SplitCastActions`, `TransferAnnotations.castSpellEventAnnotations` | `absent` |
| [MDFC](actions/MDFC.md) | `ActionMapper.buildMdfcLandAction` (linked printing), `PriorityActionCandidates` (separate spell and land candidates), `ActionMapper.addMdfcFaceActions`, `ActionMapper.addZoneMdfcBackCast`, `TransferAnnotations.castSpellEventAnnotations` | `partial` |
| [Rooms](actions/Rooms.md) | `ActionMapper.addRoomCastActions`, `CardStateDesignations` | `partial` |
| [Special](actions/Special.md) | `ActionMapper`, `CardStateDesignations`, `ActionPerformer` | `partial` |
| [Special_TurnFaceUp](actions/Special_TurnFaceUp.md) | `ActionMapper.addSpecialTurnFaceUpActions` | `partial` |

### Designations

| Entity | Owner | Status |
|---|---|---|
| [AnimatedLand](designations/AnimatedLand.md) | `EarthbendEmitter`, `AnnotationBuilder.manaCreatureDesignation` | `partial` |
| [DayNight](designations/DayNight.md) | `DayNightDesignationKind`, `AnnotationBuilder.dayNightDesignation`, `AnnotationBuilder.gainDesignationOnGame`, `AnnotationBuilder.loseDesignationOnGame` | `partial` |
| [Intensity](designations/Intensity.md) | — | `absent` |
| [Monarch](designations/Monarch.md) | `EmblemSnapshot`, `MonarchCatalog`, `PersistentFeedBuilder`, `MonarchDesignationKind`, `AnnotationBuilder.gainDesignation` | `implemented` |
| [PlayerSpeed](designations/PlayerSpeed.md) | `AnnotationBuilder.playerSpeedDesignation`, `PlayerSpeedDesignationKind`, `StateMapper`, `PlayerSpeedTrigger`, `SnapshotCapture` | `implemented` |
| [Plotted](designations/Plotted.md) | `CardStateDesignations`, `AnnotationBuilder.plottedDesignation`, `PlottedDesignationKind` | `partial` |
| [Prepared](designations/Prepared.md) | `CardStateDesignations`, `AnnotationBuilder.preparedDesignation`, `PreparedDesignationKind`, `PersistentFeedBuilder` | `implemented` |
| [Ring-bearer](mechanics/TheRingTemptsYou.md) | `SnapshotCapture`, `AnnotationBuilder.ringBearerDesignation`, `RingBearerKind` | implemented |
| [Saddled](designations/Saddled.md) | `CardStateDesignations`, `AnnotationBuilder.saddledDesignation`, `SaddledDesignationKind` | `implemented` |
| [Solved](designations/Solved.md) | `CardStateDesignations`, `AnnotationBuilder.solvedDesignation`, `SolvedDesignationKind` | `implemented` |
| [Suspected](designations/Suspected.md) | `CardStateDesignations`, `AnnotationBuilder.suspectedDesignation`, `AnnotationPipeline` | `implemented` |

### Prompts

| Entity | Owner | Status |
|---|---|---|
| [ActionsAvailableReq](prompts/ActionsAvailableReq.md) | `ActivatedActionEmitter` (inactive activations), `ActionMapper` (inactive casts and priority projection), `InvariantChecker`, `AbilityRegistry`, `BundleBuilder`, `BlockingInteractionMaterializer`, `ActionPerformer`, `MatchActionWindowRuntime.claimPriority`, `OpeningHandActionCoordinator`, `MatchBlockingInteractionRuntime.submitOpeningHandActions` | `partial` |
| [AssignDamageReq](prompts/AssignDamageReq.md) | `BlockingInteractionMaterializer.damage`, `CombatHandler.onAssignDamage`, `MatchBlockingInteractionRuntime.submitDamageCommand`, `MatchBlockingInteractionRuntime.resendDamage` | `partial` |
| [CastingTimeOptionsReq](prompts/CastingTimeOptionsReq.md) | `CastingTimeOptionsBuilder`, `ModalChoiceWindowCapture`, `ModalChoiceWindowMaterializer`, `DeferredCastCostPlanMaterializer`, `DeferredCastWindowRuntime`, `MatchModalChoiceRuntime`, `MatchResolutionCastCostRuntime` | `partial` |
| [ChooseStartingPlayerReq](prompts/ChooseStartingPlayerReq.md) | `LifecycleMessageMaterializer.initialBundle`, `GsmBuilder.buildInitialGameState`, `GsmBuilder.buildDealHand` (human pending seats), `MulliganHandler` | `partial` |
| [DeclareAttackersReq](prompts/DeclareAttackersReq.md) | `RequestBuilder.buildDeclareAttackersReq` (legal recipients per attacker), `RuntimeCombatWindow`, `BundleBuilder`, `CombatHandler`, `ForgeAiPolicy.chooseAttackers`, `SuppliedDecisionMapper.attackers` (offered recipients for advised and supplied attacks) | `partial` |
| [DeclareBlockersReq](prompts/DeclareBlockersReq.md) | `RequestBuilder.buildDeclareBlockersReq`, `BlockRequirements`, `BlockRestrictions`, `RuntimeCombatWindow`, `CombatHandler.onDeclareBlockers` | `partial` |
| [DistributionReq](prompts/DistributionReq.md) | `DistributionWindowMaterializer`, `MatchDistributionInteractionRuntime` | `partial` |
| [GroupReq](prompts/GroupReq.md) | `GroupingWindowMaterializer`, `MatchGroupingInteractionRuntime`, `GsmBuilder.buildGroupReq`, `MulliganHandler.onGroupResp`, `MatchLifecycleRuntime.publishHumanMulliganPrompt` | `partial` |
| [IntermissionReq](prompts/IntermissionReq.md) | `BundleBuilder.prepareGameOverBundle`, `MatchGameOverRuntime` | `partial` |
| [NumericInputReq](prompts/NumericInputReq.md) | `BlockingInteractionMaterializer.numeric`, `NumericInputHandler` | `partial` |
| [OptionalActionMessage](prompts/OptionalActionMessage.md) | `BlockingInteractionMaterializer`, `OptionalActionGate`, `MatchCutCoordinator.submitOptionalAnswer`, `PlayerController.chooseBinary` for voluntary untap | `partial` |
| [OrderReq](prompts/OrderReq.md) | `OrderWindowMaterializer`, `MatchOrderInteractionRuntime` | `partial` |
| [PayCostsReq](prompts/PayCostsReq.md) | `OneShotPayCostsMaterializer`, `OneShotPayCostsWindowCapture`, `ManaSourcePaymentMaterializer`, `GatherCountersWindowMaterializer`, `MatchOneShotPayCostsRuntime` | `partial` |
| [SearchFromGroupsReq](prompts/SearchFromGroupsReq.md) | `SearchWindowMaterializer`, `MatchSearchInteractionRuntime` | `partial` |
| [SearchReq](prompts/SearchReq.md) | `SearchWindowMaterializer`, `RequestBuilder.buildSearchRequest`, `MatchSearchInteractionRuntime` | `partial` |
| [SelectCountersReq](prompts/SelectCountersReq.md) | — | `absent` |
| [SelectFromGroupsReq](prompts/SelectFromGroupsReq.md) | — | `absent` |
| [SelectNReq](prompts/SelectNReq.md) | `TargetingCoordinator`, `CardSelectWindowMaterializer`, `StaticChoiceWindowMaterializer`, `RevealChoiceWindowMaterializer`, `SelectNEnvelope`, `SettledPromptOwner` | `partial` |
| [SelectNgroupReq](prompts/SelectNgroupReq.md) | — | `absent` |
| [SelectReplacementReq](prompts/SelectReplacementReq.md) | `ReplacementWindowMaterializer`, `MatchReplacementInteractionRuntime` | `partial` |
| [SelectTargetsReq](prompts/SelectTargetsReq.md) | `BundleBuilder.targetingSupplements`, `TargetingWindowMaterializer`, `TargetingWindowCapture`, `TargetingCoordinator`, `TargetingHandler` | `partial` |

### Annotations

| Entity | Owner | Status |
|---|---|---|
| [AbilityInstanceCreated](annotations/AbilityInstanceCreated.md) | `AnnotationBuilder.abilityInstanceCreated`, `ZoneTransferDetector.detectStackAbilityAppearances`, `TransferAnnotations`, `AnnotationPipeline`, `StateProjectionCompiler`, `FrameIdResolver.manaAbilityForgeId` | `partial` |
| [AbilityInstanceDeleted](annotations/AbilityInstanceDeleted.md) | `AnnotationBuilder.abilityInstanceDeleted`, `TransferAnnotations`, `AnnotationPipeline`, `ZoneTransferDetector`, `SourcedContinuousEffects` | `implemented` |
| [AbilityWordActive](annotations/AbilityWordActive.md) | `AnnotationBuilder.abilityWordActive`, `AbilityWordScanner`, `AbilityWordValueRecognizers`, `AbilityWordTriggerRecognizers`, `PersistentAbilityWordFeedBuilder`, `ConvokeContributor` | `partial` |
| [AddAbility](annotations/AddAbility.md) | `AnnotationBuilder.addAbilityLayered`, `AnnotationBuilder.addAbilityPacked`, `AnnotationBuilder.addAbilityMulti`, `MechanicAnnotations`, `AbilityRegistry.grantedAbilityEntries` (activated, triggered, static and replacement abilities), `EffectTracker` (a keyword grant's ability slot), `StateMapper` (layered keyword grant visibility), `GameBridge.grantedKeywordAbilityGrpId` and `KeywordGrpIds` (source and shared rows, including resolving Defender grants) | `partial` |
| [BoonInfo](annotations/BoonInfo.md) | — | `absent` |
| [CardRevealed](annotations/CardRevealed.md) | `AnnotationBuilder.cardRevealed`, `RevealStateContributor`, `CardRevealedKind` | `partial` |
| [CastingTimeOption](annotations/CastingTimeOption.md) | `AnnotationBuilder.castingTimeOption`, `AnnotationBuilder.castingTimeOptionKicker`, `AnnotationBuilder.castingTimeOptionAdditionalCost`, `AnnotationBuilder.castingTimeOptionChosenCost`, `AnnotationBuilder.castingTimeOptionChooseX`, `TargetingWindowCapture`, `TransferAnnotations` | `partial` |
| [ChoiceResult](annotations/ChoiceResult.md) | `AnnotationBuilder.choiceResult`, `AnnotationPipeline`, `MatchStaticChoiceInteractionRuntime`, `MatchCardSelectInteractionRuntime`, `PlayerController.notifyOfValue`, `RevealTrackingAiController.notifyOfValue`, `PlayerController.chooseNumber`, `RevealTrackingAiController.chooseNumber` | `partial` |
| [ClassLevel](annotations/ClassLevel.md) | `SnapshotCapture`, `PersistentFeedBuilder`, `AnnotationBuilder.classLevel`, `ClassLevelKind` | `implemented` |
| [CoinFlip](annotations/CoinFlip.md) | `AnnotationBuilder.coinFlip`, `AnnotationPipeline`, `BundleBuilder`, `GameEventCollector` | `partial` |
| [CopiedObject](annotations/CopiedObject.md) | `PermanentCopy`, `ObjectMapper`, `PermanentCopyEffects` | `partial` |
| [Counter](annotations/Counter.md) | `AnnotationBuilder.counter`, `AnnotationBuilder.playerCounter`, `AnnotationBuilder.counterWithIdentity`, `AnnotationBuilder.keywordCounterGrant`, `PersistentAnnotationStore` (counter identity, in-place count updates, keyword grants), `CounterKind` (expiry on zone handoff or token deletion), `MechanicAnnotations`; `AnnotationPipeline` resolves the target's identity at the counter event. `CounterTypes` maps Forge enum constants or keyword titles to GRE counter types, also used by `GameBridge` for seeded counters. Types without a GRE equivalent produce no annotation. Embedding hosts can opt into `ForgeCounterSnapshot` totals on public object and player state through `ObjectMapper` and `PlayerMapper`; each updated object or player replaces its own list, which is empty after the last such counter is removed. | `partial` |
| [CounterAdded](annotations/Counter.md) | `AnnotationBuilder.counterAdded`, `AnnotationBuilder.playerCounterAdded`; same event-time target identity and numeric type as the persistent counter row. Types without a GRE equivalent produce no row. | `partial` |
| [CounterRemoved](annotations/Counter.md) | `AnnotationBuilder.counterRemoved`, `AnnotationBuilder.playerCounterRemoved`; same event-time target identity and numeric type as the persistent counter row, or `CombatAnnotations` for loyalty or defense loss caused by damage. Types without a GRE equivalent produce no row. | `partial` |
| [ControllerChanged](annotations/ControllerChanged.md) | `ContinuousEffectCapture`, `SourcedContinuousEffects` for end-of-turn layers from Forge's GainControl API, `MechanicAnnotations` for other controller changes, `LegacyControlContinuity` for cleanup during overlaps | `partial` |
| [DamageDealt](annotations/DamageDealt.md) | `AnnotationBuilder.damageDealt`, `CombatAnnotations`, `GameEventCollector`. Each hit can name a battlefield identity that arrived earlier in the same frame. Damage to a planeswalker or battle has its row too, and the loyalty or defense counter removal it causes names the same source. | `implemented` |
| [DamagedThisTurn](annotations/DamagedThisTurn.md) | `AnnotationBuilder.damagedThisTurn`, `CombatAnnotations`, `PersistentAnnotationStore` | `partial` |
| [DelayedTriggerAffectees](annotations/DelayedTriggerAffectees.md) | `AnnotationBuilder.delayedTriggerAffectees`, `PersistentTemporaryFeedBuilder` | `partial` |
| [DieRoll](annotations/DieRoll.md) | `AnnotationBuilder.dieRoll`, `AnnotationPipeline`, `GameEventCollector` | `partial` |
| [DisplayCardUnderCard](annotations/DisplayCardUnderCard.md) | `MechanicAnnotations`, `PersistentFeedFactsCapture`, `PersistentFeedBuilder`, `PersistentAnnotationStore`, `AnnotationBuilder.displayCardUnderCard` | `implemented` (temporary exile includes registered delayed battlefield returns with remembered cards even without a trigger holder) |
| [DungeonStatus](annotations/DungeonStatus.md) | `AnnotationBuilder.dungeonStatus`, `PersistentFeedBuilder` | `partial` |
| [DynamicAbility](annotations/DynamicAbility.md) | `DynamicAbilities`, `EffectTracker`, `MechanicAnnotations`, `DynamicAbilityKind`, `ActionMapper` | `partial` |
| [EnteredZoneThisTurn](annotations/EnteredZoneThisTurn.md) | `AnnotationBuilder.enteredZoneThisTurn`, `TransferAnnotations.annotationsForTransfer`, `EnteredZoneThisTurnKind` | `partial` |
| [FaceDown](annotations/FaceDown.md) | `AnnotationBuilder.faceDownPersistent`, `PersistentFeedBuilder` | `partial` |
| [GroupedIds](annotations/GroupedIds.md) | — | `absent` |
| [InstanceRevealedToOpponent](annotations/InstanceRevealedToOpponent.md) | `AnnotationBuilder.instanceRevealedToOpponent`, `OpponentKnowledgeTracker`, `RevealStateContributor`, `InstanceRevealedToOpponentKind` | `partial` |
| [LayeredEffect](annotations/LayeredEffect.md) | `SourcedContinuousEffects` (resolved animation, control and static Aura characteristics), `AnnotationPipeline.computeRemainingAnnotations` (resolving pumps), `MechanicAnnotations.effectAnnotations`, `AnnotationBuilder.layeredEffect`, `AnnotationBuilder.addAbilityPacked` | `partial` |
| [LayeredEffectCreated](annotations/LayeredEffectCreated.md) | `AnnotationBuilder.layeredEffectCreated`, `AnnotationBuilder.layeredEffectDestroyed`, `AnnotationBuilder.layeredEffect`, `ResolutionLifecycleRule` (permanent entry), `EffectTracker.diffBoosts` (identities of statics that do not apply yet), `SourcedContinuousEffects` (resolved animation, control and static Aura characteristics) | `implemented` |
| [LinkInfo](annotations/LinkInfo.md) | `ProjectionCardReferences.titleId` (single named choice), `AnnotationBuilder.linkInfoChoice`, `AnnotationBuilder.linkInfoActivatedAbility`, `AnnotationPipeline`, `PersistentFeedBuilder`, `CardRepository.findChoiceAbilityGrpId`, `SqliteCardRepository.findChoiceAbilityGrpId`, `LinkInfoChoiceKind`, `LinkInfoStackAbilityKind` | `partial` |
| [LoopCount](annotations/LoopCount.md) | — | `absent` |
| [LoyaltyActivationsRemaining](annotations/LoyaltyActivationsRemaining.md) | `SnapshotCapture.captureCard`, `PersistentFeedBuilder`, `LoyaltyActivationsRemainingKind` | emitted |
| [ManaPaid](annotations/ManaPaid.md) | `AnnotationBuilder.manaPaid`, `TransferAnnotations`, `GameEventCollector`, `SacrificeManaPlan` | `implemented` |
| [MiscContinuousEffect](annotations/MiscContinuousEffect.md) | `SnapshotCapture`, `HandLimitEffects`, `TimedQualificationProjection` | `partial` |
| [ModifiedColor](annotations/ModifiedColor.md) | `ContinuousEffectCapture`, `SourcedContinuousEffects`, `AnnotationBuilder.modifiedColorLayeredEffect` | `partial` (literal color Set through `AffectedDefined$ Enchanted`; Add, dynamic and perpetual branches not emitted) |
| [ModifiedCost](annotations/ModifiedCost.md) | `RoomState`, `EffectTracker`, `AnnotationBuilder.removeAbility`, `ObjectMapper` | `partial` |
| [ModifiedLife](annotations/ModifiedLife.md) | `AnnotationBuilder.modifiedLife`, `AnnotationPipeline`, `GameEventCollector` (gain source, resolving loss and life cost payer), `InvariantChecker`, `AbilityCreationFirstRule`, `CombatAnnotations` | `partial` |
| [ModifiedName](annotations/ModifiedName.md) | `SourcedContinuousEffects`, `AnnotationBuilder.modifiedNameLayeredEffect` (literal Aura names with a known title), `AnnotationBuilder.removeAbility` (locked Room doors), `SnapshotCapture`, `ObjectMapper` | `partial` (no row without a title identity, including Honest Work's Humble Merchant if absent from the catalog) |
| [ModifiedPower](annotations/ModifiedPower.md) | `AnnotationBuilder.layeredEffect`, `AnnotationBuilder.counter`, `AnnotationBuilder.earthbendModifiedPowerLayeredEffect`, `EarthbendEmitter`, `MechanicAnnotations`, `SourcedContinuousEffects` | `partial` |
| [ModifiedToughness](annotations/ModifiedPower.md) | `AnnotationBuilder.layeredEffect`, `AnnotationBuilder.counter`, `AnnotationBuilder.earthbendModifiedToughnessLayeredEffect`, `EarthbendEmitter`, `MechanicAnnotations`, `SourcedContinuousEffects` | `partial` |
| [ModifiedType](annotations/ModifiedType.md) | `AnnotationBuilder.modifiedTypeLayeredEffect`, `AnnotationBuilder.earthbendModifiedTypeLayeredEffect`, `VehicleAttachContributor`, `EarthbendEmitter`, `ModifiedTypeForCrewKind`, `SourcedContinuousEffects` | `partial` |
| [ObjectIdChanged](annotations/ObjectIdChanged.md) | `AnnotationBuilder.objectIdChanged`, `ZoneTransferDetector`, `TransferAnnotations.annotationsForTransfer`, `AnnotationOrderEnforcer` | `partial` |
| [ObjectsSelected](annotations/ObjectsSelected.md) | — | `absent` |
| [PhaseOrStepModified](annotations/PhaseOrStepModified.md) | `AnnotationBuilder.phaseOrStepModified`, `AnnotationBuilder.newTurnStarted`, `AnnotationPipeline`, `StateProjectionCompiler`, `BundleBuilder.buildPhaseTransitionDiff` | `implemented` |
| [PhasedIn](annotations/PhasedIn.md) | `AnnotationBuilder.phasedPermanent`, `AnnotationPipeline` | `partial` |
| [PhasedOut](annotations/PhasedOut.md) | `AnnotationBuilder.phasedPermanent`, `AnnotationPipeline`, `StateZoneProjection` | `partial` |
| [PlayerSubmittedTargets](annotations/PlayerSubmittedTargets.md) | `AnnotationBuilder.playerSubmittedTargets`, `StateProjectionCompiler` | `implemented` |
| [PredictedDirectDamage](annotations/PredictedDirectDamage.md) | `AnnotationBuilder.predictedDirectDamage`, `PredictedDirectDamageContributor`, `PredictedDirectDamageKind`, `PredictedDamage` (marked ability and Forge's NumDmg amount, read with the stack) | `implemented` |
| [Qualification](annotations/Qualification.md) | `AnnotationBuilder.qualification`, `PersistentFeedBuilder`, `PersistentFeedFactsCapture`, `TimedQualificationProjection`, `QualificationKind`, `QualificationType` | `partial` |
| [RemoveAbility](annotations/RemoveAbility.md) | `AnnotationBuilder.removeAbility`, `AnnotationPipeline.abilityRemovalAnnotations`, `KeywordGrpIds` (the row a lost keyword removes), `ObjectMapper` | `partial` |
| [ReplacementEffect](annotations/ReplacementEffect.md) | `AnnotationBuilder.replacementEffect`, `BlockingInteractionMaterializer.etbPayLifeOptional`, `EtbReplacementEffectKind` | `partial` |
| [ResolutionComplete](annotations/ResolutionComplete.md) | `AnnotationBuilder.resolutionComplete`, `TransferAnnotations.annotationsForTransfer`, `ResolutionLifecycleRule` (permanent entry) | `implemented` |
| [ResolutionStart](annotations/ResolutionStart.md) | `AnnotationBuilder.resolutionStart`, `TransferAnnotations.annotationsForTransfer`, `SnapshotCapture.captureStack` (executing ability), `StateProjectionCompiler`, `AnnotationPipeline` | `partial` |
| [ShouldntPlay](annotations/ShouldntPlay.md) | `AnnotationBuilder.redundantActivation`, `VehicleAttachContributor` | `partial` |
| [Scry](annotations/Scry.md) | `AnnotationBuilder.scry`, `MechanicAnnotations` | `partial` |
| [Shuffle](annotations/Shuffle.md) | `AnnotationBuilder.shuffle`, `StateMapper.planShuffleIdentities`, `StateMapper.applyShuffleIdentityPlans`, `LibraryArrivalShufflePlanner`, `ShuffleFollowsArrivalRule` | `partial` |
| [SyntheticEvent](annotations/SyntheticEvent.md) | `AnnotationBuilder.syntheticEvent`, `AnnotationBuilder.schemeSetInMotion`, `CombatAnnotations`, `AnnotationPipeline` | `partial` |
| [TappedUntappedPermanent](annotations/TappedUntappedPermanent.md) | `AnnotationBuilder.tappedUntappedPermanent`, `SourceSacrificeCostRule`, `TransferAnnotations`, `MechanicAnnotations`, `AnnotationPipeline`, `GameEventCollector` | `partial` |
| [TargetSpec](annotations/TargetSpec.md) | `TargetGroupShapes`, `TargetingCoordinator.recordCompletedTargetSpec`, `TargetingCoordinator.isSpellTargeting` (source card identity), `AnnotationContext.stackEntryIidByAbilityId`, `AnnotationContext.targetSpecStackAbilityIid`, `AnnotationBuilder.targetSpec`, `TargetSpecContributor`, `TargetSpecKind`, `SourcedContinuousEffects` (standing animations) | `implemented` |
| [TemporaryPermanent](annotations/TemporaryPermanent.md) | `AnnotationBuilder.temporaryPermanent`, `PersistentTemporaryFeedBuilder` | `implemented` |
| [TriggeringObject](annotations/TriggeringObject.md) | `AnnotationBuilder.triggeringObject`, `AnnotationPipeline`, `TriggeringObjectProjection`, `ZoneTransferDetector` (source zone) | `partial` |
| [UserActionTaken](annotations/UserActionTaken.md) | `ZoneTransferDetector`, `AnnotationBuilder.userActionTaken`, `TransferAnnotations` | `implemented` |
| [ZoneTransfer](annotations/ZoneTransfer.md) | `GameEventCollector` (cast printing), `AnnotationBuilder.zoneTransfer`, `ZoneTransferDetector`, `TransferCategoryResolver`, `ZoneMoveLedger`, `TransferAnnotations.annotationsForTransfer`. The detector expands consecutive moves through a face-up battlefield or graveyard lifetime when the ordered moves match the prior and final zones. The intermediate ID has a public Limbo object for the transfer frame and can take or deal damage during its battlefield lifetime. | `partial` |

Annotation types without a page have no Contract to check. This table records
only whether Leyline emits each one and which builder owns it. A type moves to
the table above when its page is written.

| Type | Owner | Emission |
|---|---|---|
| `AbilityExhausted` | `AbilityExhaustionFactsCapture`, `AnnotationBuilder.abilityExhausted` | emitted for Boast, Exhaust, Power-Up and battlefield abilities with a scripted per-turn activation limit |
| `Attachment` | `GameBridge.seedAttachmentAnnotations`, `MechanicAnnotations`, `AnnotationBuilder.attachment` (card instances and player seats) | emitted |
| `AttachmentCreated` | `GameEventCollector`, `MechanicAnnotations`, `AnnotationBuilder.attachmentCreated`, `ResolutionLifecycleRule` (permanent entry) | emitted |
| `ColorProduction` | `AnnotationBuilder.colorProduction` | emitted |
| `CrewedThisTurn` | `AnnotationBuilder.crewedThisTurn` | emitted |
| `Designation` | `AnnotationBuilder.designation` | emitted |
| `DisqualifiedEffect` | — | `absent` |
| `GainDesignation` | `AnnotationBuilder.gainDesignation` | emitted |
| `GamewideHistoryCount` | — | `absent` |
| `HighlightReason` | — | `absent` |
| `LayeredEffectDestroyed` | `AnnotationBuilder.layeredEffectDestroyed` | emitted |
| `LoseDesignation` | `AnnotationBuilder.loseDesignation` | emitted |
| `LossOfGame` | `AnnotationBuilder.lossOfGame` | emitted |
| `ManaDetails` | `AnnotationBuilder.manaDetails` | emitted |
| `MultistepEffectComplete` | `AnnotationPipeline` | `partial` |
| [MultistepEffectStarted](annotations/MultistepEffectStarted.md) | `BundleBuilder.prepareGroupingWindow`, `StateProjectionCompiler` | `partial` |
| `NewTurnStarted` | `AnnotationBuilder.newTurnStarted`, `AnnotationPipeline` | emitted |
| `ObjectsToDistinguish` | — | `absent` |
| [PermanentRegenerated](annotations/PermanentRegenerated.md) | — | `absent` |
| `PlayerSelectingTargets` | `AnnotationBuilder.playerSelectingTargets` | emitted |
| `PowerToughnessModCreated` | `AnnotationBuilder.powerToughnessModCreated` | emitted |
| [RegeneratePending](annotations/RegeneratePending.md) | — | `absent` |
| `RemoveAttachment` | `AnnotationBuilder.removeAttachment` | emitted |
| `ReplacementEffectApplied` | — | `absent` |
| `RevealedCardCreated` | `AnnotationBuilder.revealedCardCreated` | emitted |
| `RevealedCardDeleted` | `AnnotationBuilder.revealedCardDeleted` | emitted |
| `SaddledThisTurn` | `AnnotationBuilder.saddledThisTurn` | emitted |
| `SelectNdecoration` | `AnnotationBuilder.selectNDecoration` | emitted |
| `SupplementalText` | — | `absent` |
| `SuppressedPowerAndToughness` | `AnnotationBuilder.suppressedPowerAndToughness` | emitted |
| `TextChange` | `AnnotationBuilder.removeAbility` | emitted on locked Room doors |
| `TokenCreated` | `AnnotationBuilder.tokenCreated` | emitted |
| `TokenDeleted` | `AnnotationBuilder.tokenDeleted` | emitted |
| `TurnPermanent` | — | `absent` |
| `UseOrCostsManaCost` | — | `absent` |
| `WinTheGame` | — | `absent` |

### Mechanics

A mechanic row names the code that owns the mechanic-specific behavior. Shapes
shared with other mechanics are covered by the entity rows above. A mechanic
Leyline cannot play at all is `absent`.

| Entity | Owner | Status |
|---|---|---|
| [Afterlife](mechanics/Afterlife.md) | `AnnotationPipeline`, `TriggeringObjectProjection`, `AnnotationBuilder.tokenCreated` | `implemented` |
| [Ascend](mechanics/Ascend.md) | `PersistentAbilityWordFeedBuilder`, `PersistentFeedBuilder`, `SeatDesignation`, `AnnotationBuilder.seatDesignation` | `implemented` |
| [Backup](mechanics/Backup.md) | `TargetingWindowCapture`, `ProjectionCardReferences` | `implemented` |
| [BattleCry](mechanics/BattleCry.md) | `MechanicAnnotations`, `AnnotationPipeline` | `partial` |
| [BeamMeUp](mechanics/BeamMeUp.md) | `CastRails`, `PlayerController.chooseCardsForCost`, `OneShotPayCostsMaterializer` | `implemented` |
| [Behold](mechanics/Behold.md) | `AnnotationBuilder.castingTimeOption` | `partial` |
| Blight | `DeferredCastCostPlanMaterializer`, `DeferredCastCostPlan` | `implemented` |
| Blitz | `CastRails`, `BoundCard` | `implemented` |
| [Boast](mechanics/Boast.md) | `AnnotationBuilder.abilityExhausted`, `ActivatedActionEmitter` | `implemented` |
| [Cascade](mechanics/Cascade.md) | `PlayerController.playSaFromPlayEffect`, `BlockingInteractionMaterializer`, `StackAbilityGrpIdResolver`, `GameEventCollector`, `ZoneMoveLedger` | `partial` |
| [Casualty](mechanics/Casualty.md) | `DeferredCastCostPlanMaterializer`, `TransferCategoryResolver` | `partial` |
| [Cleave](mechanics/Cleave.md) | `CastRails`, `BoundCard`, `AnnotationBuilder.castingTimeOption` | `implemented` |
| [CollectEvidence](mechanics/CollectEvidence.md) | `PersistentAbilityWordFeedBuilder`, `PersistentFeedFactsCapture`, `TransferCategoryResolver` | `implemented` |
| [Companion](mechanics/Companion.md) | `GsmBuilder.buildDealHand`, `CompanionAction`, `ActionMapper`, `PersistentFeedBuilder`, `GameEventCollector`, `TransferAnnotations` | `implemented` |
| [Convoke](mechanics/Convoke.md) | `ManaSourcePaymentMaterializer`, `TransferAnnotations`, `PersistentAbilityWordFeedBuilder`, `ConvokeContributor` | `implemented` |
| CraftWith | `ActivatedActionEmitter`, `PlayerController` | `implemented` |
| [Crew](mechanics/Crew.md) | `TapPaymentDescriptor`, `VehicleAttachContributor`, `AnnotationBuilder.crewedThisTurn`, `OneShotPayCostsMaterializer` | `partial` |
| [Cycling](mechanics/Cycling.md) | `ActivatedActionEmitter`, `TransferCategoryResolver`, `ZoneMoveLedger` | `implemented` |
| Dash | `CastRails`, `BoundCard` | `implemented` |
| [Decayed](mechanics/Decayed.md) | `PersistentTemporaryFeedBuilder`, `ProjectionCardReferences`, `StateMapper` | `implemented` |
| [Delve](mechanics/Delve.md) | `CostPaymentCoordinator`, `OneShotPayCostsMaterializer` | `partial` |
| [Discover](mechanics/Discover.md) | `PlayerController.playSaFromPlayEffect`, `BlockingInteractionMaterializer`, `StackAbilityGrpIdResolver`, `ZoneTransferDetector` | `partial` |
| [Disguise](mechanics/Disguise.md) | `CastRails`, `ActionMapper.addSpecialTurnFaceUpActions`, `PersistentFeedBuilder` | `partial` |
| [Disturb](mechanics/Disturb.md) | `CastRails`, `ActionMapper`, `ZoneMapper.addDisturbBackObject`, `GameEventCollector` | `partial` |
| [DoubleTeam](mechanics/DoubleTeam.md) | `AbilityRemoval`, `AnnotationPipeline.abilityRemovalAnnotations`, `ObjectMapper` | `partial` |
| [Earthbend](mechanics/Earthbend.md) | `EarthbendEmitter`, `EarthbendTracker` | `implemented` |
| [Emerge](mechanics/Emerge.md) | `CastRails`, `TargetingCoordinator.choosePermanentsToSacrifice` | `partial` |
| [EmpowerJace](mechanics/EmpowerJace.md) | `GameEventCollector`, `SnapshotCapture`, `StateMapper`, `ObjectMapper.buildFromSnapshot` | `partial` |
| [Enchant](mechanics/Enchant.md) | `TargetingWindowMaterializer`, `AnnotationBuilder.attachment` | `implemented` |
| [Endure](mechanics/Endure.md) | `ConfirmActionPlanner`, `OptionalActionGate` | `implemented` |
| [Enlist](mechanics/Enlist.md) | `PromptJournal`, `GameEventCollector`, `OneShotPayCostsWindowCapture` | `implemented` |
| [Equip](mechanics/Equip.md) | `AnnotationBuilder.attachmentCreated`, `AnnotationBuilder.attachment` | `implemented` |
| [Escape](mechanics/Escape.md) | `CastRails`, `OneShotPayCostsMaterializer` | `partial` |
| [Evoke](mechanics/Evoke.md) | `CastRails`, `PersistentTemporaryFeedBuilder` | `implemented` |
| [Exploit](mechanics/Exploit.md) | `CardSelectWindowMaterializer`, `SelectNEnvelope` | `partial` |
| [Extort](mechanics/Extort.md) | `CostPaymentCoordinator.requestOwnManaCost` | `implemented` |
| [Firebending](mechanics/Firebending.md) | `ManaSnapshotCapture`, `ManaDetailsContributor` | `implemented` |
| [Flashback](mechanics/Flashback.md) | `CastRails`, `DynamicAbilities`, `CastChoices`, `TargetingWindowCapture`, `GameEventCollector`, `TransferAnnotations.castSpellEventAnnotations` | `implemented` |
| Flurry | `AbilityWordScanner`, `AbilityWordTriggerRecognizers` | `implemented` |
| [Foretell](mechanics/Foretell.md) | `CastRails`, `PersistentFeedBuilder` | `partial` |
| [Gift](mechanics/Gift.md) | `DeferredCastCostPlanMaterializer`, `CastingTimeOptionsBuilder` | `implemented` |
| [Harmonize](mechanics/Harmonize.md) | `CastRails`, `TransferAnnotations.castSpellEventAnnotations` | `partial` |
| [Impending](mechanics/Impending.md) | `CastRails`, `ZoneTransferDetector` | `implemented` |
| [Improvise](mechanics/Improvise.md) | `ManaSourcePaymentMaterializer`, `MatchManaSourcePaymentRuntime` | `implemented` |
| [Increment](mechanics/Increment.md) | `TriggeringObjectProjection`, `AnnotationPipeline` | `implemented` |
| Infusion | `AbilityWordScanner`, `AbilityWordTriggerRecognizers` | `implemented` |
| [JobSelect](mechanics/JobSelect.md) | `AnnotationBuilder.attachmentCreated`, `MechanicAnnotations` | `implemented` |
| [JumpStart](mechanics/JumpStart.md) | `CastRails`, `TransferAnnotations.castSpellEventAnnotations` | `partial` |
| [Learn](mechanics/Learn.md) | `CardSelectWindowMaterializer` | `implemented` |
| [Madness](mechanics/Madness.md) | `CastRails`, `ReplacementWindowCapture`, `TransferCategoryResolver` | `partial` |
| [ManifestDread](mechanics/ManifestDread.md) | `CardSelectWindowCapture`, `PersistentFeedBuilder`, `ActionMapper.addSpecialTurnFaceUpActions` | `partial` |
| [MaxSpeed](mechanics/MaxSpeed.md) | `AnnotationBuilder.playerSpeedDesignation`, `EffectTracker` | `implemented` |
| [Mentor](mechanics/Mentor.md) | `TargetingCoordinator`, `TargetingWindowCapture` | `implemented` |
| [Mobilize](mechanics/Mobilize.md) | `PersistentTemporaryFeedBuilder`, `PersistentFeedBuilder` | `implemented` |
| [Mutate](mechanics/Mutate.md) | `DeckPrintings` (top component), `CastRails`, `TargetingWindowCapture`, `ZoneTransferDetector` | `partial` |
| [Ninjutsu](mechanics/Ninjutsu.md) | `ActionMapper`, `OneShotPayCostsMaterializer`, `ZoneTransferDetector` | `partial` |
| [Offspring](mechanics/Offspring.md) | `DeferredCastCostPlanMaterializer`, `GameEventCollector` | `implemented` |
| [OpeningHand](mechanics/OpeningHand.md) | `OpeningHandActionCoordinator`, `BlockingInteractionMaterializer.openingHandActions`, `MatchBlockingInteractionRuntime.submitOpeningHandActions`, `ForgeCardRepository`, `TransferAnnotations`, `TransferCategoryResolver` | `partial` |
| Opus | `OpusAbilityWordFeedBuilder`, `CastAbilityWordScanner` | `implemented` |
| [Overload](mechanics/Overload.md) | `CastRails`, `GameEventCollector` | `partial` |
| [Paradigm](mechanics/Paradigm.md) | `SpellAbilityShapes`, `StateZoneProjection.paradigmSourceStackIid`, `PlayerController`, `MatchCutCoordinator.publishCardCopyCreated` | `partial` |
| PlayerControl | `PriorityLoopCoordinator`, `ActionMapper`, `SnapshotCapture`, `ZoneMapper` | `partial` |
| [PowerUp](mechanics/PowerUp.md) | `AbilityExhaustionFactsCapture` | `implemented` |
| Proliferate | `ChooseEntitiesPlanner` | `implemented` |
| [Prowess](mechanics/Prowess.md) | `AnnotationPipeline`, `EffectTracker` | `partial` |
| [Reconfigure](mechanics/Reconfigure.md) | `AbilityRegistry`, `ActivatedActionEmitter`, `TargetingWindowCapture`, `GameEventCollector` | `implemented` |
| Renew | `ActionMapper` | `implemented` |
| Retrace | `CastRails`, `ActionPerformer` | `implemented` |
| [Saddle](mechanics/Saddle.md) | `TapPaymentDescriptor`, `OneShotPayCostsMaterializer`, `AnnotationPipeline`, `CardStateDesignations` | `implemented` |
| [SagaChapter](mechanics/SagaChapter.md) | `AnnotationPipeline` | `implemented` |
| [Sneak](mechanics/Sneak.md) | `CastRails`, `OneShotPayCostsMaterializer`, `GameEventCollector` | `partial` |
| [Specialize](mechanics/Specialize.md) | `CostDecision`, `StaticChoiceWindowMaterializer`, `GrpIdResolver` | `partial` |
| [Spectacle](mechanics/Spectacle.md) | `CastRails`, `GameEventCollector` | `partial` |
| [Spree](mechanics/Spree.md) | `ModalChoiceWindowMaterializer`, `CastingTimeOptionsBuilder` | `implemented` |
| [Station](mechanics/Station.md) | `OneShotPayCostsMaterializer`, `AbilityWordScanner` | `partial` |
| [Storied](mechanics/Storied.md) | `PersistentAbilityWordFeedBuilder`, `PersistentFeedBuilder`, `SeatDesignation`, `AnnotationBuilder.seatDesignation` | `implemented` |
| [TheRingTemptsYou](mechanics/TheRingTemptsYou.md) | `EmblemSnapshot`, `RingCatalog`, `PersistentFeedBuilder`, `RingBearerKind` | `partial` |
| Surge | `CastRails` | `implemented` |
| [Teamwork](mechanics/Teamwork.md) | `DeferredCastCostPlanMaterializer`, `TapPaymentDescriptor`, `GameEventCollector` | `partial` |
| [Tiered](mechanics/Tiered.md) | `ModalChoiceWindowMaterializer`, `CastingTimeOptionsBuilder` | `implemented` |
| [Training](mechanics/Training.md) | `StackAbilityGrpIdResolver`, `PersistentAbilityWordFeedBuilder` | `partial` |
| [Unearth](mechanics/Unearth.md) | `ActionMapper`, `ZoneTransferDetector`, `PersistentTemporaryFeedBuilder` | `partial` |
| [Ward](mechanics/Ward.md) | `PlayerController`, `CostPaymentCoordinator.payOptionalManaCost`, `CostPaymentCoordinator.requestOptionalManaPayment` | `partial` |
| [Warp](mechanics/Warp.md) | `CastRails`, `GameEventCollector`, `ZoneTransferDetector` | `implemented` |
| [Waterbend](mechanics/Waterbend.md) | `ManaSourcePaymentMaterializer`, `DeferredCastCostPlanMaterializer`, `GameEventCollector` | `implemented` |

## Exceptions

Each exception is written so it can be filed as an issue unchanged: what the
contract says, what Leyline does, and the owner to change. Exceptions are
grouped by family, then by entity.

### Model and stream exceptions

#### AnnotationOrdering

- **`diverges`** — [Identity before reference](stream/annotation-ordering.md#identity-before-reference)
  - Contract: `LayeredEffectCreated` and `ChoiceResult` rows that name a new
    ID come before its `ObjectIdChanged`.
  - Leyline: moves `ObjectIdChanged` ahead of every row that names its
    `new_id`, including those rows.
  - Owner: `ObjectIdChangedFirstRule`
- **`diverges`** — [Incremental changes to one object](stream/annotation-ordering.md#incremental-changes-to-one-object)
  - Contract: when one resolution changes an object in several steps, the
    rows follow the order of those steps.
  - Leyline: reorders every same-object row into the precedence table's
    order, even for changes made one after another. When the object's own
    ability attaches it, `AttachmentCreated` stays ahead of that object's
    `LayeredEffectCreated` rows
    ([AnnotationOrdering.attach-before-effect](stream/annotation-ordering.md#AnnotationOrdering.attach-before-effect)).
  - Owner: `SameCardIncrementalRule`, `ResolutionLifecycleRule`

#### IdentityAndZones

- **`diverges`** — [IdentityAndZones.limbo-retires](model/identity-and-zones.md#IdentityAndZones.limbo-retires)
  - Contract: a GSM that retires a visible object's ID re-sends that old ID's
    `GameObjectInfo` in Limbo.
  - Leyline: lists the old ID in Limbo but keeps its `GameObjectInfo` only for
    staged moves; ordinary moves send no object for it.
  - Owner: `ZoneTransferDetector`, `ZoneHandoffProjection`
- **`compat`** — [Open points](model/identity-and-zones.md#open-points), Graveyard and Exile member order
  - Contract: the order of Graveyard and Exile members is not yet known.
  - Leyline: lists Graveyard and Exile members newest first.
  - Owner: `ZoneMapper.clientOrderedZone`

#### Messages

- **`absent`** — [Messages.undo-full](stream/messages.md#Messages.undo-full)
  - Contract: an undo rewinds to an earlier state through a `Full` GSM with
    `update=Undo`.
  - Leyline: never emits `update=Undo` and does not handle `UndoReq`, so a
    player cannot undo, although some prompts set `allowUndo`.
  - Owner: `MatchConnection`
- **`absent`** — [Messages.queued-shape](stream/messages.md#Messages.queued-shape),
  [Messages.queued-closure](stream/messages.md#Messages.queued-closure),
  [Messages.queued-other-seat](stream/messages.md#Messages.queued-other-seat)
  - Contract: the other seat's still-cancellable commitment is published on
    `QueuedGameStateMessage` before a regular GSM closes it.
  - Leyline: never sends `QueuedGameStateMessage`. The builder exists but has
    no production caller; the recipient sees the other seat's cast only in the
    regular GSM that commits it.
  - Owner: `BundleBuilder.queuedGameState`
- **`absent`** — [Forced actions](stream/messages.md#forced-actions)
  - Contract: an action the server applies on a seat's behalf is reported as
    an `EdictalMessage`.
  - Leyline: never sends `EdictalMessage`. The builder exists but has no
    production caller.
  - Owner: `BundleBuilder.edictalPass`
- **`diverges`** — [Messages.pending-count](stream/messages.md#Messages.pending-count)
  - Contract: `pendingMessageCount` counts every message after the GSM in the
    array, including a `PromptReq` before the decision message.
  - Leyline: sets `pendingMessageCount=1` when it sends a coin-flip or
    starting-player `PromptReq` before the request, so the count is one short.
    A puzzle opening that only synchronizes state omits the pending count.
    A puzzle opening that includes an actions request announces one message.
  - Owner: `BundleBuilder`, `GsmBuilder.embedActions`, `MatchLifecycleRuntime`,
    `LifecycleMessageMaterializer`
- **`diverges`** — [Messages.action-rail-envelope](stream/messages.md#Messages.action-rail-envelope)
  - Contract: the GSM action rail carries no `Pass` or `FloatMana` rows.
  - Leyline: copies every action of the following `ActionsAvailableReq` onto
    the GSM rail, including `Pass` and `FloatMana` rows stripped to their
    action type.
  - Owner: `ActionMapper.stripActionForGsm`, `GsmBuilder.embedActions`
- **`absent`** — [Messages.action-rail-opponent](stream/messages.md#Messages.action-rail-opponent) *(provisional statement)*
  - Contract: the GSM action rail is board state for both seats, restated
    whether or not the recipient holds priority.
  - Leyline: fills the rail only on GSMs that carry or echo a priority
    decision, and only with that decision's actions, stamped with the
    recipient's or the priority player's seat. Opponent actions never appear.
  - Owner: `GsmBuilder.embedActions`, `StateMapper`

#### Priority

- **`diverges`** — [Priority.yield-turn](stream/priority.md#Priority.yield-turn) *(provisional statement)*
  - Contract: when a turn yield ends with its turn, the next settings
    response carries `autoPassOption=Clear`.
  - Leyline: restores `autoPassOption=ResolveMyStackEffects` when the yield
    ends.
  - Owner: `PriorityPolicyRuntime`
- **`absent`** — [Priority.resting-clear](stream/priority.md#Priority.resting-clear)
  - Contract: after the mulligan decision the server sends an unrequested
    settings response with `autoPassOption=Clear`.
  - Leyline: keeps `ResolveMyStackEffects` as the current option and sends no
    settings response at that point.
  - Owner: `PriorityPolicyRuntime`
- **`diverges`** — [Priority.yield-skips-attack](stream/priority.md#Priority.yield-skips-attack) *(provisional statement)*
  - Contract: a turn yield set before combat on the seat's own turn gets no
    `DeclareAttackersReq` that turn.
  - Leyline: still requests the declaration when declaring no attackers is
    not legal, such as with a creature that must attack.
  - Owner: `PriorityLoopCoordinator.declareAttackers`
- **`diverges`** — [Priority.opponent-stack-no-action](stream/priority.md#Priority.opponent-stack-no-action) *(provisional statement)*
  - Contract: ordinary priority passes on mana alone against an opposing spell.
  - Leyline: after blocks, a smart stop can offer a mana ability that
    sacrifices a blocker even with a spell on the stack.
  - Owner: `PriorityPolicyRuntime`, `PriorityLoopCoordinator`
- **`compat`** — [Open points](stream/priority.md#open-points), smart stops
  - Contract: the full set of smart windows and exceptions for mana abilities
    is open.
  - Leyline: when enabled, [smart stops](../priority-flow.md#smart-stops)
    add ordinary action requests after blocks, before certain spells and
    triggers resolve and at steps where the next decision can be too late.
  - Owner: `PriorityLoopCoordinator`, `PriorityPolicyRuntime`
- **`diverges`** — [Priority.own-combat-spells-only](stream/priority.md#Priority.own-combat-spells-only) *(provisional statement)*
  - Contract: ordinary unrestricted spells alone skip the first window at
    the seat's own beginning of combat.
  - Leyline: smart stops make an exception for a spell that can prevent a
    mandatory attack.
  - Owner: `StepPriority`, `PriorityPolicyRuntime`
- **`compat`** — [Open points](stream/priority.md#open-points), windows at the seat's own beginning of combat
  - Contract: which activated abilities, special actions and spells limited to
    combat open a window there is not yet known, nor whether one opens after
    every kind of action in the step.
  - Leyline: opens the window for any of them the seat can use now, and
    whenever the seat gets priority again in that step.
  - Owner: `PriorityActionCandidates.hasOnlyUnrestrictedSpells`,
    `PriorityPolicyRuntime`

#### Timers

- **`diverges`** — [Timers.set-inactivity-only](stream/timers.md#Timers.set-inactivity-only), clocks off
  - Contract: the seat that is asked has the running timer.
  - Leyline: `engine.timer` is `off` by default. The timers of both seats are
    then fixed rows, always marked running for seat 2, and nothing runs out.
  - Owner: `PlayerMapper.buildTimers`, `MatchClocks`
- **`diverges`** — [Timers.open-request](stream/timers.md#Timers.open-request), with `inactivity` or `turn_clocks`
  - Contract: during a game only a seat with an open request has a running clock, also
    while it chooses the starting player.
  - Leyline: the server chooses the starting player itself. `ChooseStartingPlayerReq`
    starts neither `Prologue` nor `Inactivity`. Only with `inactivity` does
    a computer seat's timer run while no person is asked.
  - Owner: `MatchClocks`
- **`absent`** — [Timers.pip-turn-end](stream/timers.md#Timers.pip-turn-end), [Timers.timeout-spend](stream/timers.md#Timers.timeout-spend), [Timers.used-up-immediate](stream/timers.md#Timers.used-up-immediate), [Timers.forced-answer](stream/timers.md#Timers.forced-answer), with `engine.timer = "turn_clocks"`
  - Contract: a player saves timeouts, spends them when a turn clock runs out,
    and is then answered for or loses.
  - Leyline: the turn clocks run and are shown, but running out has no effect.
    `pipCount` and `timeoutCount` stay zero and no `TimeoutMessage` is sent.
  - Owner: `SeatClock`, `MatchClocks`
- **`compat`** — [Timers.delay-first](stream/timers.md#Timers.delay-first), requests without a state, with `engine.timer = "turn_clocks"`
  - Contract: a fresh stretch starts with `Delay`. The message order for a
    request without a state is unconfirmed.
  - Leyline: follows the request with a `TimerStateMessage` for all viewers
    when the request starts a clock between states.
  - Owner: `MatchClocks`
- **`diverges`** — [Timers.delay-first](stream/timers.md#Timers.delay-first), the computer, with `engine.timer = "turn_clocks"`
  - Contract: every seat that has to decide uses its own turn clock.
  - Leyline: a computer seat has the six timers, but none of them runs.
  - Owner: `MatchClocks`
- **`diverges`** — [Timers.set-inactivity-only](stream/timers.md#Timers.set-inactivity-only), the computer's clock
  - Contract: every seat's `Inactivity` has behavior `Timeout`.
  - Leyline: Forge's AI has a clock and shows it, but never loses on time. It
    thinks on the engine thread and cannot be stopped in the middle of a
    decision; `engine.ai_timeout_seconds` limits each search instead.
  - Owner: `MatchClocks`

### Object exceptions

#### Ability

- **`diverges`** — [Ability.definition](object_types/Ability.md#Ability.definition), [Ability.parent](object_types/Ability.md#Ability.parent), the initiative's venture trigger
  - Contract: an `Ability`'s `grpId` is its definition, and `parentId` names
    its source instance.
  - Leyline: the venture-into-Undercity trigger that Forge hosts on its
    command-zone initiative effect is published with no `grpId` or
    `objectSourceGrpId`, and its `parentId` names a command-zone object that
    is never published. Only the speed trigger gets a fixed holder. What the
    venture trigger should name is an open point on the Ability page.
  - Owner: `SnapshotCapture.captureStack`, `SnapshotCapture.capturePending`,
    `SnapshotCapture.resolveStackSourceCardGrpId`,
    `ZoneMapper.addStackAbilitiesFromSnapshot`, `StackAbilityGrpIdResolver`,
    `ObjectMapper`
- **`diverges`** — [Ability.definition](object_types/Ability.md#Ability.definition), an ability the card catalog has no row for
  - Contract: an `Ability`'s `grpId` is its definition.
  - Leyline: an ability first published for its tap or counter payment, such
    as a crew activation, has no `grpId`. One already on the stack, such as a
    trigger that asks for the payment as it resolves or a crew ability once
    paid for, carries its source card's `grpId`. The payment prompt records a
    `MissingLabel` prompt option gap. No current card is known to reach this.
  - Owner: `OneShotPayCostsWindowCapture.freezePromptSource`, `StateProjectionCompiler`,
    `StackAbilityGrpIdResolver`, `SnapshotCapture.captureStack`
- **`diverges`** — [Ability.definition](object_types/Ability.md#Ability.definition), a modal choice of a copy the card catalog has no row for
  - Contract: an `Ability`'s `objectSourceGrpId` is its source card's
    definition.
  - Leyline: a copy that keeps its own name can lack a row. It is offered the
    copied card's modes. A trigger published for that request has no
    `objectSourceGrpId`, the `Modal` row of a choice that is not a trigger has
    no `grpId`, and a `MissingLabel` prompt option gap is recorded. Once the
    mode is chosen the trigger loses its own `grpId` too, against
    [CastingTimeOptionsReq.trigger-keeps-grpid](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.trigger-keeps-grpid)
    (provisional). An activated ability repeats its own `grpId` as
    `objectSourceGrpId`. No current card is known to reach this.
  - Owner: `ModalChoiceWindowCapture`, `ModalChoiceWindowMaterializer`,
    `SnapshotCapture.captureStack`, `StackAbilityGrpIdResolver`,
    `ZoneMapper.addStackAbilitiesFromSnapshot`
- **`absent`** — [Zone and visibility](object_types/Ability.md#zone-and-visibility), abilities in Pending
  - Contract: abilities can wait in the Pending zone, for example triggers
    the player is ordering.
  - Leyline: Pending holds only triggered abilities a player is ordering.
    Mana activations produce no `Ability` object, and every other ability
    object is on the Stack.
  - Owner: `ZoneMapper.addStackAbilitiesFromSnapshot`, `SnapshotCapture.capturePending`
- **`diverges`** — [Ability.created](object_types/Ability.md#Ability.created), modal triggered abilities not being ordered
  - Contract: the `AbilityInstanceCreated` row naming an `Ability` object
    is in the GSM where the object first appears.
  - Leyline: a modal triggered ability that is not ordered with other
    triggers first appears in the GSM of its mode request, a modal
    `CastingTimeOptionsReq` or a label `SelectNReq`, without the row; the row
    comes in the GSM after the mode is chosen. If no mode is chosen, the
    object is deleted and the row never comes. One the player orders is
    announced with its row in Pending, before its mode request, and gets no
    second row.
  - Owner: `StagedTriggers`

#### DisturbBack

- **`absent`** — [DisturbBack.every-zone](object_types/DisturbBack.md#DisturbBack.every-zone),
  [DisturbBack.disturb-cast](object_types/DisturbBack.md#DisturbBack.disturb-cast) *(provisional statement)*
  - Contract: a card with a Disturb back face carries its companion in every
    zone the parent is projected in, including the Stack and the Battlefield.
  - Leyline: emits `DisturbBack` only for cards projected in a hand, graveyard,
    sideboard or visible library. A card on the Stack, on the Battlefield or in
    Exile has no companion.
  - Owner: `ZoneMapper.addDisturbBackObject`, `StateMapper`

#### MDFCBack

- **`absent`** — [MDFCBack.back-identity](object_types/MDFCBack.md#MDFCBack.back-identity),
  [MDFCBack.selected-back](object_types/MDFCBack.md#MDFCBack.selected-back),
  [MDFCBack.remap](object_types/MDFCBack.md#MDFCBack.remap)
  - Contract: a visible modal double-faced card projects a back-face companion
    that carries the other face and follows the parent through remaps.
  - Leyline: never emits `MDFCBack`. The projection layer supports only
    `Adventure` and `Omen` companions, so a modal double-faced card shows no
    alternate-face object.
  - Owner: `LinkedFaceCompanionProjector`

#### RevealedCard

- **`diverges`** — [RevealedCard.source-zone](object_types/RevealedCard.md#RevealedCard.source-zone)
  - Contract: only a card revealed from a hand gets a `RevealedCardCreated`
    row and a Revealed zone membership.
  - Leyline: emits `RevealedCardCreated` and lists the `RevealedCard` in the Revealed
    zone for every reveal, whatever its source zone.
  - Owner: `RevealStateContributor`, `StateMapper`
- **`diverges`** — [RevealedCard.created](object_types/RevealedCard.md#RevealedCard.created)
  - Contract: `RevealedCardCreated` carries the revealed card's instance ID as
    both `affectorId` and `affectedIds`.
  - Leyline: the reveal path for cards revealed to the opponent sets only
    `affectedIds`. The path for a permanent bounced to its owner's hand sets
    both.
  - Owner: `RevealStateContributor`, `AnnotationBuilder.revealedCardCreated`
- **`compat`** — [RevealedCard](object_types/RevealedCard.md#zone-and-visibility), tables of more than two
  - Contract: describes a reveal between two players.
  - Leyline: a card revealed to every other player still in the game is
    `Public` and lists each of them in `viewers`. A card revealed to only some
    of them is `Private`, reaches only those players, and leaves no
    `CardRevealed` or `InstanceRevealedToOpponent` row for anyone. When one
    opponent is left, a library card shown only to them counts as `Private`:
    Forge reports a table reveal and a private look the same way.
  - Owner: `StateMapper.recipientScopedReveals`, `GameBridge.closeBundleFrame`

#### RoomLeft

- **`absent`** — [RoomLeft.pair-together](object_types/RoomLeft.md#RoomLeft.pair-together),
  [RoomLeft.selected-door](object_types/RoomLeft.md#RoomLeft.selected-door),
  [RoomLeft.battlefield-persist](object_types/RoomLeft.md#RoomLeft.battlefield-persist)
  *(provisional statements)*
  - Contract: a Room projects both door companions, the Stack parent adopts the
    cast door's `grpId`, and the pair persists onto the Battlefield when the
    parent instance ID is preserved.
  - Leyline: never emits `RoomLeft` or `RoomRight`. The Room is projected as one
    `Card`; door identity appears only as the stack `grpId` and the door
    designation on the parent.
  - Owner: `LinkedFaceCompanionProjector`

#### RoomRight

- **`absent`** — [RoomRight.pair-together](object_types/RoomRight.md#RoomRight.pair-together),
  [RoomRight.selected-door](object_types/RoomRight.md#RoomRight.selected-door),
  [RoomRight.battlefield-persist](object_types/RoomRight.md#RoomRight.battlefield-persist)
  *(provisional statements)*
  - Contract: a Room projects both door companions, the Stack parent adopts the
    cast door's `grpId`, and the pair persists onto the Battlefield when the
    parent instance ID is preserved.
  - Leyline: never emits `RoomRight` or `RoomLeft`. The Room is projected as one
    `Card`; door identity appears only as the stack `grpId` and the door
    designation on the parent.
  - Owner: `LinkedFaceCompanionProjector`

#### SplitLeft

- **`absent`** — [SplitLeft.pair-together](object_types/SplitLeft.md#SplitLeft.pair-together),
  [SplitLeft.selected-face](object_types/SplitLeft.md#SplitLeft.selected-face)
  *(provisional statement)*
  - Contract: a split card's projection carries both half companions, and the
    Stack parent adopts the selected half's `grpId`.
  - Leyline: never emits `SplitLeft` or `SplitRight`. A split half is projected
    as an ordinary `Card` on the Stack, with the face `grpId` and no companion
    pair.
  - Owner: `LinkedFaceCompanionProjector`

#### SplitRight

- **`absent`** — [SplitRight.pair-together](object_types/SplitRight.md#SplitRight.pair-together),
  [SplitRight.selected-face](object_types/SplitRight.md#SplitRight.selected-face)
  *(provisional statement)*
  - Contract: a split card's projection carries both half companions, and the
    Stack parent adopts the selected half's `grpId`.
  - Leyline: never emits `SplitRight` or `SplitLeft`. A split half is projected
    as an ordinary `Card` on the Stack, with the face `grpId` and no companion
    pair.
  - Owner: `LinkedFaceCompanionProjector`

### Action exceptions

#### Activate

- **`compat`** — [Open points](actions/Activate.md#open-points), `shouldStop` and sources outside the observed zones
  - Contract: open. [Activate.should-stop-default](actions/Activate.md#Activate.should-stop-default)
    sets `shouldStop` on offers outside the active player's beginning of
    combat and the window after attackers are declared. In those two, some
    offers lack it, for reasons not known. Sources in exile, the command
    zone or a library have not been seen.
  - Leyline: sets `shouldStop` on every affordable offer, in every step, and
    gives sources in exile, the command zone or a library the same fields as
    hand and graveyard sources.
  - Owner: `ActivatedActionEmitter`, `ActionMapper`

- **`compat`** — alternative costs for [Activate](actions/Activate.md)
  - Leyline: distinct ways to activate the same catalog ability use distinct
    `uniqueAbilityId` handles on the source. The Forge catalog has a row for
    each ability that a static made by a card's own effect grants, such as
    the static of an emblem, so these offers have handles too. If no catalog
    row names the ability, Leyline logs the miss once per ability in the match and leaves
    the offer without a handle. It keeps only the first payable offer with
    no ability selectors per source, so omitting payment details from a reply
    cannot select a different price. A reply with a nonzero handle must match
    an active offer with that handle in the current priority window. A reply
    that omits the handle can still select an unambiguous offer.
  - Owner: `ObjectMapper.planActivationOccurrences`, `ActivatedActionEmitter`, `ActionMapper`, `AbilityIdentityLedger`, `RuntimeActionWindow.resolveOfferedSelection`

#### Activate_Mana

- **`compat`** — [Activate_Mana.occurrence-row](actions/Activate_Mana.md#Activate_Mana.occurrence-row)
  - Leyline: a basic land type supplies the definition even when it has no
    printed slot. In that case the offer omits the occurrence ID. So does the
    offer of a mana ability that a resolved effect granted, because the
    object lists no row for it. A static's grant keeps its listed row.
  - Owner: `AbilityRegistry.resolveActivated`, `ActivatedActionEmitter`

- **`compat`** — [Offer](actions/Activate_Mana.md#offer) and
  [Activate_Mana.batchable-mana-cost](actions/Activate_Mana.md#Activate_Mana.batchable-mana-cost)
  - Leyline: states the mana fee after Forge's cost adjustments on active
    and inactive offers. The fee does not decide whether the offer is active
    and is separate from the mana the ability is predicted to make. An active
    battlefield offer with predicted output is batchable only if the adjusted
    fee is empty; inactive offers are not batchable.
  - Owner: `ActivatedActionEmitter`, `ActionManaCosts.computeEffectiveCost`
- **`compat`** — [CastingTimeOptionsReq open points](prompts/CastingTimeOptionsReq.md#open-points), a symbol payable with life
  - Contract: whether such a mana ability sends a `ManaType` request is not
    yet known.
  - Leyline: asks between the accepted `ActivateMana` action and its payment,
    but not for a mana ability used while another cost is being paid.
  - Owner: `DeferredCastCostPlanMaterializer`, `ActionPerformer`
- **`compat`** — [Open points](actions/Activate_Mana.md#open-points), `isBatchable` and single-color `manaSelections`
  - Contract: whether an offer from a source outside the battlefield is
    batchable, and whether a fixed-color ability carries `manaSelections`, is
    not yet known.
  - Leyline: sets `isBatchable` false for abilities whose mana is decided
    later, such as special mana, and for every source outside the
    battlefield; sends `manaSelections` for every ability that names its
    colors, including single-color ones. For a color already chosen on the
    source, Leyline uses Forge's resolved mana production. An ability that
    makes several mana of that color offers its full output in one option.
    When Forge finds no colors for a tap-only ability that reflects cards'
    colors, Leyline offers the activation with no payment options or
    selections and sets `isBatchable` to false. The player can still tap the
    source and the activation reports its ability without a mana payment.
    When mana depends on a permanent sacrificed as a cost, the payable
    offer likewise has no payment options or selections and is not
    batchable. Forge determines the actual mana types after the sacrifice;
    Leyline asks for a color then if there is a choice.
  - Owner: `ActivatedActionEmitter`, `ActionManaCosts.fixedManaTokens`, `StaticChoiceCoordinator.chooseColor`
- **`diverges`** — [Activate_Mana.paid](actions/Activate_Mana.md#Activate_Mana.paid), mana floated before it pays
  - Contract: when an activation's mana pays for a spell being cast,
    `ManaPaid` comes before the activation's `AbilityInstanceDeleted`. The
    order of the rows for an activation that only floats mana is an open
    point on the page.
  - Leyline: reports a floated activation's whole bracket, including
    `AbilityInstanceDeleted`, in the frame that makes the mana; the spell
    that later spends it adds only `ManaPaid`. Mana left over from an
    automatic spell or companion payment also adds only `ManaPaid` on a later
    automatic payment when Forge retains the same mana units.
    An activation that floats mana by sacrificing its source (a Treasure) reports no
    `AbilityInstanceCreated`, `UserActionTaken` or `AbilityInstanceDeleted`.
  - Owner: `GameEventCollector`, `TransferAnnotations`
- **`diverges`** — [Activate_Mana.cost-sacrifice](actions/Activate_Mana.md#Activate_Mana.cost-sacrifice), sacrifices outside a cast or floated bracket
  - Contract: a permanent other than the source that a mana ability's cost
    sacrifices moves inside the activation's bracket, by the ability.
  - Leyline: does so when the mana pays for a cast or activation or is
    floated. When it pays a cost while something resolves (a ward or
    "unless" payment) or a companion's cost, the sacrifice keeps its own
    `ObjectIdChanged` and `ZoneTransfer`, named by the source. A source that
    sacrifices itself (a Treasure) reports its own rows without the ability
    as `affectorId`; when such a source's mana pays a spell, its other cost
    sacrifices (Krark-Clan Ironworks sacrificing an artifact and then
    itself) keep their own rows too.
  - Owner: `AnnotationContext.manaCostSacrifices`, `SacrificeManaPlan`, `TransferAnnotations`
- **`diverges`** — [Activate_Mana.bracket](actions/Activate_Mana.md#Activate_Mana.bracket) and [Activate_Mana.paid](actions/Activate_Mana.md#Activate_Mana.paid), spell payment across an additional-cost prompt
  - Contract: activation follows the cost's state changes, and `ManaPaid`
    for a spell precedes the producer's `AbilityInstanceDeleted`.
  - Leyline: when paying for a spell sacrifices the source before an
    additional-cost prompt, `UserActionTaken` precedes the sacrifice transfer
    and the ability is deleted in the same frame. The later payment frame
    names the original source instance and the spell's stack instance in
    `ManaPaid`. If Forge returns the mana on cancellation, its pool entries
    name the original source instance as well. A same-frame cast still
    places `ManaPaid` inside the bracket.
  - Owner: `GameEventCollector`, `SacrificeManaPlan`, `TransferAnnotations`, `ManaSnapshotCapture`

#### Cast

- **`compat`** — [Offer](actions/Cast.md#offer), selecting an alternative cost
  - Contract: `alternativeGrpId` identifies the alternative cost.
  - Leyline: a `Cast` reply naming a nonzero `alternativeGrpId` must match an
    active offer with that cost. An unavailable cost leaves the priority
    window open. A compact reply may still omit other selectors when the
    remaining fields identify the offer.
  - Owner: `MatchActionWindowRuntime.claimPriority`
- **`compat`** — [Offer](actions/Cast.md#offer), a spell's own conditional cost
  - Contract: `alternativeGrpId` identifies the alternative cost.
  - Leyline: when the spell's own static ability supplies an alternative
    cost, its row identifies a separate `Cast`. The ordinary hand offer
     keeps the same face's legal basic spell, inactive if unaffordable.
     A marked variant cannot stand in for a forbidden ordinary spell.
     A spell with no printed mana cost keeps its unmarked alias for its
     sole conditional price, when Forge offers that way to cast it.
     Additional-cost choices still follow submission.
   - Owner: `ActionMapper.classifyHandCasts`, `CastRails`
- **`compat`** — [Open points](actions/Cast.md#open-points), Mayhem spell casts
  - Contract: the Mayhem-specific offer fields are open.
  - Leyline: intrinsic Mayhem uses the card's own Mayhem ability row as
    `alternativeGrpId` and on each mana requirement, with Mayhem base ID
    `383` as the fallback when that row is absent. Granted Mayhem uses the
    granting keyword's ability row when the catalog resolves it. The
    native Arena catalog lookup cannot resolve `Mayhem:CardManaCost`, so
    that offer uses base ID `383` even when the same card has an intrinsic
    Mayhem row. The Forge catalog assigns the grant a catalog ability row.
    The graveyard card supplies `instanceId`, `facetId`, and
    `alternativeSourceZcid`. Forge supplies the cast, controls when it is
    legal (CR 702.187b), and evaluates cost and affordability with the
    prospective cast's source zone and ability. Mayhem lands use the
    ordinary land-play action.
  - Owner: `CastRails`, `BoundCard`, `ActionMapper`, `ActionManaCosts`
- **`compat`** — [Offer](actions/Cast.md#offer), alternative casts without a cast rail
  - Contract: an alternative-cost cast carries the cost's ability definition
    as `alternativeGrpId`; how each keyword family other than the ones the
    page lists is offered is not yet known.
  - Leyline: a keyword or alternative-cost cast no cast rail describes, such
    as bestow, prototype or More Than Meets the Eye, from the hand or the
    command zone, is a `Cast` whose `alternativeGrpId` is the ability's own
    keyword row, with that row on each `manaCost` entry. When no row
    resolves, the cast is not offered. Prototype is offered this way, not as
    a separate action type.
  - Owner: `ActionMapper.addHandAltCostCastActions`, `ActionMapper.configureZoneCastFallback`
- **`compat`** — [Offer](actions/Cast.md#offer), life or energy in place of mana
  - Contract: an alternative-cost cast carries its cost's ability definition
    in `alternativeGrpId`.
  - Leyline: when Forge supplies a play option that pays life or energy
    instead of mana without granting a new casting zone, the offer uses the granting face's
    exact ability row. A targeting spell carries that row in its first stack
    frame. A grant with no matching row has no separate offer. Each split
    half and the fused cast use their own `grpId` beside the grant row.
    Adventure, Omen and modal back faces keep their supported payments;
    other payments are recorded as dedicated-face omissions. Nissa,
    Worldsoul Speaker's eight-energy cast takes this shape; how the client
    presents it is unconfirmed. Forge applies
    the payment and controls the grant's scope and uses. For [additional-cost choices](actions/Cast.md#Cast.choose-or-cost),
    the life or energy offer leaves additional mana out of `manaCost`. The cast
    retains the payable Forge option and pays its additional cost.
  - Owner: `GrantedAlternativeCosts`, `AdditionalCostChoices`, `ActionMapper.addHandAltCostCastActions`, `SplitCastActions`
- **`compat`** — [Offer](actions/Cast.md#offer), another object's free cast from hand
  - Contract: an alternative-cost cast carries its cost's ability definition
    in `alternativeGrpId`.
  - Leyline: when another permanent lets a card in hand be cast without
    paying its mana cost, as Zaffai and the Tempests does, the printed cast
    stays offered and the free cast is a second `Cast` whose
    `alternativeGrpId` is the granting face's exact ability row; the player
    picks one (CR 118.9). The cast's `UserActionTaken` and stack frame carry
    the same row. A grant with no matching row stays the card's single cast,
    as before. Each split half and the fused spell use their own `grpId`
    with the same choice of costs. Without a grant row, each keeps its
    first Forge candidate as a single unmarked offer.
    Forge controls the grant's scope and uses.
  - Owner: `GrantedAlternativeCosts`, `ActionMapper.addHandAltCostCastActions`, `SplitCastActions`
- **`diverges`** — [Offer](actions/Cast.md#offer), requirement order
  - Contract: `manaCost` normally lists the generic requirement first;
    `{3}{B/G}{B/G}` is `{Generic, 3}` then `{[Black, Green], 2}`.
  - Leyline: lists single colors, then two-color hybrids, then Phyrexian
    symbols, then generic, so `{3}{B/G}{B/G}` is `{[Black, Green], 2}` then
    `{Generic, 3}`.
  - Owner: `ActionManaCosts.forgeManaCostToRequirements`
- **`compat`** — [Open points](actions/Cast.md#open-points), repeated Phyrexian symbols
  - Contract: how identical Phyrexian symbols appear in `manaCost` is not yet
    known.
  - Leyline: identical Phyrexian symbols share one requirement's `count`.
  - Owner: `ActionManaCosts.forgeManaCostToRequirements`

#### Dedicated face payments

- **`compat`** — [Adventure](actions/CastAdventure.md#open-points),
  [Omen](actions/CastOmen.md#open-points), [MDFC](actions/MDFC.md#open-points),
  [Rooms](actions/Rooms.md#open-points)
  - Contract: no reply selector is established for two prices on the same
    dedicated face action.
  - Leyline: preserves one offer per face in hand and binds it to a Forge
    candidate the player can pay for, when one is available. It favors a
    waived mana cost or a `{0}` alternative unless another payable cast
    allows positive X (CR 107.3b). It does not substitute a new nonmana price
    that the action cannot display. If none is payable, the existing inactive
    offer stays. A cast selected through Zaffai and the Tempests spends the
    turn's permission; there is no second Adventure offer to pay mana instead.
  - Owner: `ActionMapper.chooseDedicatedCast`, `ActionAvailability`, `PriorityActionCandidates`

#### CastAdventure

- **`diverges`** — [CastAdventure.request-face](actions/CastAdventure.md#CastAdventure.request-face)
  - Contract: the `ActionsAvailableReq` offer carries `grpId` naming the
    Adventure face and `facetId` naming the parent.
  - Leyline: sets `grpId` to the permanent face and sends no `facetId`.
  - Owner: `ActionMapper.buildAdventureAction`
- **`compat`** — [CastAdventure.permission-pair](actions/CastAdventure.md#CastAdventure.permission-pair)
  - Leyline: an exile or graveyard permission with a resolvable source
    ability carries both ids, for example Kess's graveyard permission.
    When no exact ability row can be resolved, the existing single offer
    omits both fields. The library and command-zone offers keep their
    existing shape.
  - Owner: `ActionMapper.withAdventurePermission`

#### CastOmen

- **`absent`** — [CastOmen.request-face](actions/CastOmen.md#CastOmen.request-face)
  - Contract: the `ActionsAvailableReq` offer carries `grpId` naming the Omen
    face and `facetId` naming the parent.
  - Leyline: supplies both fields for a non-hand `CastOmen` when the face
    has a catalog identity. The hand offer still carries neither field.
  - Owner: `ActionMapper.buildOmenAction`
- **`absent`** — [CastOmen.permission-pair](actions/CastOmen.md#CastOmen.permission-pair) *(provisional statement)*
  - Contract: a cast through a non-hand permission carries `sourceId` and
    `abilityGrpId` together, identifying the permission.
  - Leyline: emits `CastOmen` from hand or an eligible non-hand zone and
    binds the selected Forge spell and its cost. Non-hand `CastOmen` does
    not send `sourceId` or `abilityGrpId`; the source fields for these
    zone permissions are unconfirmed.
  - Owner: `ActionMapper.addZoneRoomAndOmenCasts`, `ActionMapper.buildOmenAction`

#### CastRight

- **`absent`** — [CastRight.half](actions/CastRight.md#CastRight.half),
  [CastRight.accepted](actions/CastRight.md#CastRight.accepted)
  - Contract: a split half is offered as `CastRight` or `CastLeft` with the
    parent card's `grpId` and the half companion in `facetId`, and the accepted
    action is recorded with `actionType` `11` or `10`.
  - Leyline: never emits `CastRight` or `CastLeft`. Both halves are offered as
    `Cast` carrying the face `grpId`, including through a zone permission,
    and the accepted rows use `actionType` `1`. Fuse is not offered outside
    the hand.
  - Owner: `SplitCastActions`, `ActionMapper.buildZoneCastAction`, `TransferAnnotations.castSpellEventAnnotations`
- **`compat`** — [Open points](actions/CastRight.md#open-points), fused split casts
  - Contract: how a fused cast of both halves (CR 702.102) is offered is not
    yet known.
  - Leyline: a split card with Fuse in hand adds a `Cast` for the whole
    card's `grpId` at the combined mana cost of both halves. A granted free
    cast or alternative payment uses the selected half's or fused spell's
    `grpId` and the grant's `alternativeGrpId`. For a discard grant, Forge
    checks the colors of the spell as cast.
    The spell on the Stack carries the whole card's `grpId`.
    Forge supplies the fused ability, its legality and its payment.
  - Owner: `SplitCastActions`

#### MDFC

- **`absent`** — [MDFC.request-face](actions/MDFC.md#MDFC.request-face)
  - Contract: `CastMdfc` offers on `ActionsAvailableReq` carry `grpId`
    naming the selected face and `facetId` naming the parent.
  - Leyline: sends neither field on `CastMdfc`. `PlayMdfc` supplies both
    in the request and neither on the GSM rail.
  - Owner: `ActionMapper.addMdfcFaceActions`

`PlayMdfc` is also offered from a non-hand zone when Forge supplies a
legal land ability for that face. The offer carries no grant fields;
the retained Forge ability selects the face and preserves the permission
when the action is played. A playable front land remains a separate `Play`.
- **`diverges`** — [MDFC.cast-source-pair](actions/MDFC.md#MDFC.cast-source-pair) *(provisional statement)*
  - Contract: a `CastMdfc` offer that carries `sourceId` also carries
    `abilityGrpId`.
  - Leyline: sets `sourceId` to the parent instance on every `CastMdfc` offer
    and adds `abilityGrpId` only when the back-face ability resolves, so an
    offer can carry `sourceId` alone.
  - Owner: `ActionMapper.buildMdfcSpellAction`

#### Rooms

- **`diverges`** — [Rooms.door-discriminator](actions/Rooms.md#Rooms.door-discriminator),
  [Rooms.accepted](actions/Rooms.md#Rooms.accepted)
  - Contract: a door is selected by `actionType` `22` or `23`, and the accepted
    cast is recorded with the same integer.
  - Leyline: offers `CastLeftRoom` and `CastRightRoom`, then records the
    accepted cast as `UserActionTaken` `actionType` `1`, because the cast-event
    mapping recognizes no room branch. The offer and the accepted row disagree
    on the action type.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`, `ActionMapper.addRoomCastActions`
- **`absent`** — [Rooms.request-face](actions/Rooms.md#Rooms.request-face)
  - Contract: a door offer on `ActionsAvailableReq` carries `grpId` naming the
    selected door's face and `facetId` naming the parent.
  - Leyline: supplies both fields for a non-hand door cast when the face
    has a catalog identity, but does not add permission source fields.
    The hand and battlefield offers still carry neither face field.
  - Owner: `ActionMapper.addRoomCastActions`
- **`diverges`** — [Rooms.unlock-offer](actions/Rooms.md#Rooms.unlock-offer),
  [Rooms.unlock-applied](actions/Rooms.md#Rooms.unlock-applied)
  - Contract: a locked door of a Room on the Battlefield is unlocked through a
    `Special` action that applies the designation at once, without the stack.
  - Leyline: offers `CastLeftRoom` or `CastRightRoom` for the Battlefield
    Room's locked door when Forge enumerates its unlock ability. Forge pays
    and applies the selected unlock on the Battlefield without using the
    stack. Any abilities triggered by the unlock can use the stack.
  - Owner: `PriorityActionCandidates`, `ActionMapper.addRoomCastActions`

#### Special

- **`diverges`** — [Special.foretell-plot](actions/Special.md#Special.foretell-plot)
  - Contract: foretelling or plotting a card from the hand is offered as a
    `Special` action carrying the foretell or plot ability.
  - Leyline: offers both as a `Cast` with `alternativeGrpId`, then records
    the accepted foretell as `UserActionTaken` `actionType` `7`. The offer and
    the accepted row disagree on the action type.
  - Owner: `ActionMapper`, `CastRails`

#### Special_TurnFaceUp

- **`absent`** — [Special_TurnFaceUp.accepted](actions/Special_TurnFaceUp.md#Special_TurnFaceUp.accepted),
  [Special_TurnFaceUp.accepted-ability](actions/Special_TurnFaceUp.md#Special_TurnFaceUp.accepted-ability),
  [Special_TurnFaceUp.turn-transient](actions/Special_TurnFaceUp.md#Special_TurnFaceUp.turn-transient)
  - Contract: an accepted turn-face-up is recorded with `actionType` `8` and
    `alternativeGrpId`, and the event carries a `TurnPermanent` row naming the
    permanent.
  - Leyline: offers the action and applies the turn, but emits no
    `UserActionTaken` for it and no `TurnPermanent` annotation, so the accepted
    turn is visible only through the changed object projection.
  - Owner: `ActionMapper.addSpecialTurnFaceUpActions`
- **`absent`** — [Special_TurnFaceUp.request-identity](actions/Special_TurnFaceUp.md#Special_TurnFaceUp.request-identity)
  - Contract: the `ActionsAvailableReq` offer carries the permanent's `grpId`
    and a `facetId` naming the permanent.
  - Leyline: sends neither field.
  - Owner: `ActionMapper.addSpecialTurnFaceUpActions`
- **`compat`** — [Open points](actions/Special_TurnFaceUp.md#open-points), `alternativeSourceZcid`
  - Contract: whether the source hint is always present, and what it identifies
    when it differs from `instanceId`, is not yet known.
  - Leyline: sets `alternativeSourceZcid` to the permanent's own instance ID on
    every offer.
  - Owner: `ActionMapper.addSpecialTurnFaceUpActions`
- **`compat`** — [Special_TurnFaceUp.offer](actions/Special_TurnFaceUp.md#Special_TurnFaceUp.offer), ordinary manifest
  - Contract: `alternativeGrpId` names the per-card turn-face-up ability; the
    ability that turns an ordinarily manifested creature card face up for its
    mana cost is not known.
  - Leyline: names the manifest dread ability (`351`) on that offer, as it
    does for a manifest-dreaded card. A manifested card with morph gets a
    second offer naming its own morph ability at its morph cost.
  - Owner: `ActionMapper.addSpecialTurnFaceUpActions`

### Designation exceptions

#### AnimatedLand

- **`absent`** — [AnimatedLand.persistent-shape](designations/AnimatedLand.md#AnimatedLand.persistent-shape) *(provisional statement)*
  - Contract: a land that currently has creature characteristics carries a
    persistent `Designation` with `DesignationType` `23` and its controlling
    seat.
  - Leyline: emits the designation only for earthbend animation. A land animated
    by any other effect carries no designation.
  - Owner: `EarthbendEmitter`

#### DayNight

- **`diverges`** — [DayNight.flip-in-place](designations/DayNight.md#DayNight.flip-in-place)
  - Contract: a flip rewrites the existing persistent row in place and sends
    only the incoming state's `GainDesignation`.
  - Leyline: sends the outgoing state's `LoseDesignation` beside the incoming
    `GainDesignation`.
  - Owner: `AnnotationBuilder.loseDesignationOnGame`

#### Intensity

- **`absent`** — [Intensity](designations/Intensity.md), the entity
  - Leyline: publishes no `Designation` or `GainDesignation` row for intensity,
    so the player cannot see a card's current value. Forge applies the value
    correctly (#1732).
  - Owner: `CardStateDesignations`

#### Plotted

- **`compat`** — [Open points](designations/Plotted.md#open-points), the loss row when the exile object is consumed
  - Contract: whether the plotted state emits a loss row when the exile object
    is consumed is not yet known.
  - Leyline: emits `LoseDesignation` for `18` in the GSM where the plotted role
    ends, including the cast that consumes the exile instance.
  - Owner: `CardStateDesignations`, `AnnotationBuilder.loseDesignation`

### Prompt exceptions

#### Embedded games between people

- The embedded runtime directs each choice to the connected seat that owns it.
  Every other person receives their own projected state and retains visibility of
  their own private cards. Reconnect republishes the seat's pending decision
  under fresh response identifiers.
- `MatchLifecycleRuntime.publishHumanMulliganPrompt` publishes each human
  keep, redraw and London tuck as Forge requests it. The die-roll winner
  starts automatically: `DieRollResultsResp` lists every seat, AI included, and
  `ChooseStartingPlayerReq` is omitted. A table of one person and several AI
  sends no die roll, because Forge draws its first player. Neither does a table
  of three or four that only the AI plays.
- The zones, player rows and final result of a larger table are described under
  [Commander tables of three and four](#commander-tables-of-three-and-four).

#### ActionsAvailableReq

Scripted per-turn limits are included as `maxActivations` on activation
offers. `ActivatedActionEmitter` reads the same Forge limit for mana and
non-mana actions.

Battlefield activation offers can name a permanent another player controls.
`PriorityActionCandidates` considers such sources only when they carry an
activated ability with a non-default activator restriction; Forge checks
whether the priority player meets that restriction, can act now, and can
pay. This path adds no casts or land plays.

- **`compat`** — [Open points](prompts/ActionsAvailableReq.md#open-points), which cast restrictions name a source
  - Leyline: an otherwise playable ordinary fixed-cost cast from the priority
    player's own hand appears only in `inactiveActions` when Forge prohibits
    it and the matched static ability belongs to a current face-up battlefield
    object with an existing instance ID. `disqualifyingSourceId` names that
    object. Rows carry no execution fields or binding. No source is exposed for
    hidden or off-battlefield prohibitions, or for timing or affordability alone.
  - Owner: `PriorityActionCandidates`, `ActionMapper.buildProhibitedHandCast`

- **`compat`** — [ActionsAvailableReq.permission-window](prompts/ActionsAvailableReq.md#ActionsAvailableReq.permission-window), permissions other than a play effect's free cast of a card
  - Contract: a cast-permission window, such as casting a card exiled by
    madness, is an `ActionsAvailableReq` with a permission-specific prompt,
    a `CardId` parameter, `allowCancel=No`, and the permitted `Cast` beside
    `Pass`.
  - Leyline: sends the window as a priority request for a cast a resolving
    effect grants without paying its mana cost, such as cascade, discover,
    suspend, Kari Zev's Expertise or Dreadhorde Arcanist. If Forge's
    cast-start restrictions forbid the spell, Leyline skips the window
    and lets the resolving effect handle the card. The
    prompt is `1134`, except Dreadhorde Arcanist (`7445`), Daring Waverider
    (`13194`) and Mad Wizard's Lair (`8369`), keyed by the granting ability.
    When the granting effect is the resolving spell itself, the `Cast`'s
    `sourceId` is that spell (unconfirmed). A spell with several effect
    rows names the row whose text grants the cast in the `Cast`'s `abilityGrpId`
    and the option's `castAbilityGrpId`. A cast permission that still costs
    mana or another cost in its place, such as madness or The Infamous
    Cruelclaw's discard, or that casts a copy made for it, such as Isochron
    Scepter, is an `OptionalActionMessage` sourced from the card. A card the player picked in an optional card choice (`SelectNReq`
    with `minSel` 0, such as Svella, Ice Shaper or Etali, Primal Conqueror)
    is cast with no further request. A play effect that casts a copy of the
    picked card still asks.
  - Owner: `PlayerController.playSaFromPlayEffect`, `PlayerController.chooseSingleEntityForEffect`, `BlockingInteractionMaterializer`
- **`compat`** — [Open points](prompts/ActionsAvailableReq.md#open-points), an opening-hand response that is not a client answer, and no answer
  - Contract: the client answers each opening-hand request with one offered
    `OpeningHandAction` or `Pass`; how the server answers anything else, or
    no answer, is open.
  - Leyline: answers any other response, such as several actions or an
    action that is not offered, and a timeout, with the default: the
    battlefield puts still offered are taken and the reveals declined. A
    request asked again after the player deselected a reveal therefore
    declines it at the timeout; a deselected battlefield put left in that
    request would be taken.
  - Owner: `OpeningHandActionCoordinator`, `MatchBlockingInteractionRuntime.submitOpeningHandActions`
- **`compat`** — [Candidate identity](prompts/ActionsAvailableReq.md#candidate-identity), offers that execute different Forge abilities but share one action
  - Contract: an offered action is identified by its type and the identities
    that type uses, so the response names exactly one offer.
  - Leyline: when two offers would carry equal actions, only the first is
    offered. The dropped action is absent from the request, the state's
    embedded actions and the executable offers alike, and the ability
    identity ledger counts the dropped shape.
  - Owner: `ActionMapper`
- **`compat`** — [Request](prompts/ActionsAvailableReq.md#request), an action only a mana source that costs mana can pay for
  - Contract: an action is in `actions` when it can be taken now, mana
    available included, and in `inactiveActions` when it cannot.
  - Leyline: counts toward an offer a mana ability that costs mana only
    when Forge's automatic payment would activate it: it makes at least as
    much mana as it costs, and its other costs are tapping it or sacrificing
    it when it is not a creature (Signets, filter lands, Astrolabe, Chromatic
    Star). Forge's payment does not weigh what other costs are worth (storage
    land counters, life, a discard, a sacrificed creature), does not choose
    X for a source or count mana added for mana in the pool (Doubling Cube),
    and does not spend more mana than a source returns
    (Celestial Prism, Koskun Keep's `{2}, {T}`), so a cast only such a source
    pays for is inactive. The player activates the source first, and the
    cast is offered with the floating mana.
  - Owner: `ActionAvailability.affordability`, `ActionManaCosts.canPayManaCost`

#### AssignDamageReq

- **`compat`** — [Response](prompts/AssignDamageReq.md#response) that cannot be applied
  - Contract: how the server answers a response it cannot apply is an open
    point.
  - Leyline: rejects it with `IllegalRequest` reason `InvalidOptionSelection`
    and sends the same request again under a fresh `msgId`; only that
    `msgId` answers it.
  - Owner: `CombatHandler.onAssignDamage`, `MatchBlockingInteractionRuntime.resendDamage`
- **`compat`** — [Open points](prompts/AssignDamageReq.md#open-points), when the division is asked
  - Contract: open; when the server makes the division itself rather than
    asking is unknown.
  - Leyline: asks only when there are several blockers, a trampler's damage
    exceeds its lone blocker's lethal damage, the attacker may assign as
    though it weren't blocked, or its player chose to divide its damage as
    they choose; otherwise it assigns all the damage to the
    lone blocker without a request.
  - Owner: `PlayerController.assignCombatDamage`
- **`compat`** — [Open points](prompts/AssignDamageReq.md#open-points), assigning combat damage as though the attacker weren't blocked, in the cases not yet seen
  - Contract: open for an attacked planeswalker or battle, trample, several
    blockers and a request with no blockers left.
  - Leyline: automated answers echo the proposal and decline, as does a
    timeout, which leaves the division to Forge. With no blockers left,
    `0` declines without trample, and with trample Forge deals all of the
    damage to the attacked slot whatever the answer. The attacked slot
    follows [ignore-blockers-slot](prompts/AssignDamageReq.md#AssignDamageReq.ignore-blockers-slot),
    not [trample-slot](prompts/AssignDamageReq.md#AssignDamageReq.trample-slot);
    with trample over planeswalkers, a declined excess stays on the
    attacked planeswalker, but a yes (or an automated echo with no blockers
    left) deals all of the damage to the planeswalker's controller, because
    Forge moves the defender to that player first.
  - Owner: `DamageAssignmentGate.awaitIgnoreBlockers`, `MatchBlockingInteractionRuntime.cacheDamage`
- **`compat`** — [AssignDamageReq.divide-as-chosen](prompts/AssignDamageReq.md#AssignDamageReq.divide-as-chosen), dividing combat damage as you choose or assigning it to a creature
  - Contract: the Web head's flow. Butcher Orgg and Cunning Giant, the only
    cards with these abilities, are not in the Arena client's card data, so
    the Arena head never asks either question: an accepted client limit.
  - Leyline: asks each question as an optional action without a prompt.
    Automated answers, probes and timeouts decline. Where a blocked attacker
    was just asked to assign as though it weren't blocked, the divide
    question declines without asking, because that request already carried
    the division. A yes counts only for the damage step it was given in:
    when the blocker's creatures form a band, the attacking player assigns
    the division and no request reaches the player.
  - Owner: `PlayerController.confirmStaticApplication`, `PlayerController.assignCombatDamage`, `BlockingInteractionMaterializer.damage`, `ForgeAiPolicy.declinesOptionalAction`

#### CastingTimeOptionsReq

`DeferredCastWindowRuntime` binds the request to the cost plan before
publication. Optional costs use the row IDs except for Done. For both hand
and resolution casts, `DeferredCastCostPlanMaterializer.OptionalCostRows`
sets `grpId` from the matching keyword row, or zero if none is identified.
A spell's own generic optional static uses its unique additional-cost row.
Mana choices use the IDs in prompt order. ChooseOrCost uses the nested SelectN IDs,
since all its branches share one outer row.

A spell cast while another spell or ability resolves (cascade, discover,
"you may cast" from a reveal) asks for optional costs such as kicker through
`MatchResolutionCastCostRuntime`, with the same rows, prompt `23`,
`allowCancel=Abort` and `allowUndo=true`. The request asks only for the
optional costs: a chosen one is paid on top of what the effect charges, which
is nothing for a free cast (cascade, discover) and the mana cost for a cast
that is not free. An unanswered request declines every optional cost.

Binary keyword costs such as casualty and offspring use the answer attached
to the current cast. If the cast has no deferred answer for that keyword,
including a cast offered during resolution, `CostPaymentCoordinator.chooseKeywordCostBinary`
asks through a named [SelectNReq](prompts/SelectNReq.md) with Yes and No.
An unanswered confirmation declines the cost.

- **`diverges`** — [CastingTimeOptionsReq.affected-object](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.affected-object), a spell cast during resolution
  - Contract: the spell is published on the stack before the request.
  - Leyline: Forge chooses optional costs before it moves the spell, so the
    rows name the card in the zone it is cast from (exile for cascade and
    discover); it reaches the stack after the answer.
  - Owner: `BundleBuilder.prepareResolutionCastCostWindow`
- **`compat`** — [Open points](prompts/CastingTimeOptionsReq.md#open-points), a cancel against a spell cast during resolution
  - Contract: open; what the server does with a `CancelActionReq` against
    the optional costs of a spell cast while another resolves is unknown.
  - Leyline: withdraws the cast, as declining the offer to cast would; the
    resolving effect goes on as for an uncast card (cascade puts it on the
    bottom of the library).
  - Owner: `MatchResolutionCastCostRuntime.admitLocked`, `CostPaymentCoordinator.chooseOptionalCosts`
- **`diverges`** — [Lifecycle](prompts/CastingTimeOptionsReq.md#lifecycle), paid additional cost without an identified ability
  - Contract: a paid optional cost appears as a persistent `CastingTimeOption`.
  - Leyline: when an `AdditionalCost` offer has no matching row (`grpId` zero),
    payment produces no `AdditionalCost` marker on the stack.
  - Owner: `TransferAnnotations`
- **`diverges`** — [CastingTimeOptionsReq.cost-type](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.cost-type)
  - Contract: bargain and casualty rows use the `Bargain` and `Casualty`
    types.
  - Leyline: sends every optional cost other than kicker as
    `AdditionalCost`, including bargain, casualty, offspring and conspire.
  - Owner: `DeferredCastCostPlanMaterializer`
- **`diverges`** — [CastingTimeOptionsReq.repeated-cost](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.repeated-cost) *(provisional statement)*
  - Contract: replicate is offered while casting, as a `Replicate` row with a
    number and a `Done` row.
  - Leyline: asks for the number with a separate
    [NumericInputReq](prompts/NumericInputReq.md) that accepts zero, bounded by
    what the player can pay. Squad takes the same path.
  - Owner: `PlayerController.chooseNumberForKeywordCost`
- **`compat`** — [Open points](prompts/CastingTimeOptionsReq.md#open-points), a cancel against a trigger's mode choice
  - Contract: open; what the server does with a `CancelActionReq` against a
    triggered ability's mode choice, which offers no cancel, is unknown.
  - Leyline: refuses it and keeps waiting for a mode choice.
  - Owner: `ModalChoiceWindowCapture.mayCancel`, `MatchModalChoiceRuntime.admitLocked`
- **`compat`** — [Open points](prompts/CastingTimeOptionsReq.md#open-points), weighted mode choices
  - Contract: open; how a choice whose modes spend a budget is presented
    has not been seen.
  - Leyline: infers it from the field names. A season's request carries
    `isWeighted=true`, each mode's paw count as its option's `weight`, and
    the paw budget as `maxSel`, read as the most the chosen modes' weights may
    sum to. Whatever the client sends, a selection over the budget is never
    applied: the modal request refuses it and sends the request again, and
    the named label choice offers each pick only the modes that still fit.
    The Arena client was seen to enforce a season's paw budget itself, with
    or without the weighted fields, and to accept them unchanged, so what
    `maxSel` means on a weighted request is unconfirmed either way.
  - Owner: `ModalChoiceWindowCapture`, `ModalChoiceWindowMaterializer`, `MatchModalChoiceRuntime.admitLocked`, `ModalChoicePromptAdapter`, `ModeBudget`
- **`diverges`** — [CastingTimeOptionsReq.affected-object](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.affected-object), deferred mana choices
  - Contract: the spell is published on the stack before the request.
  - Leyline: asks before starting the cast in Forge, and likewise before
    starting an activated or mana ability, where the row's `affectedId` and
    `affectorId` carry the source permanent. A mana ability never gets a stack
    object. Under `PayLifeInsteadOf:B`, a `{B}` symbol's row lists
    `ManaColor_Phyrexian` then `ManaColor_Black`. Each hybrid Phyrexian
    symbol gets a required `ManaType` row with both colors in printed order
    followed by `ManaColor_Phyrexian`. Replies keep the exact Forge symbol
    for each row, even when the printed cost has other symbols that the
    offered cost has lost to reductions. Payment applies those answers
    before reducers such as convoke run. Chosen life is committed only after
    the remaining cost is paid.
  - Owner: `DeferredCastCostPlanMaterializer`, `DeferredCastWindowRuntime`, `HybridManaChoices`, `CostPaymentCoordinator.withManaPayment`
- **`diverges`** — [CastingTimeOptionsReq.affected-object](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.affected-object), a token copy choosing a mode as it enters
  - Contract: `affectedId` and `affectorId` name an object published on the
    stack before the request.
  - Leyline: the copy is in no zone when it chooses, so both fields carry the
    instance id reserved for it. No object is sent before the answer; the token
    has that id on the battlefield afterwards.
  - Owner: `BundleBuilder.prepareModalChoiceWindow`, `ModalChoiceWindowMaterializer`
- **`compat`** — [CastingTimeOptionsReq.resp-mana-types](prompts/CastingTimeOptionsReq.md#CastingTimeOptionsReq.resp-mana-types), an unpayable hybrid payment answer
  - Contract: the server must accept a hybrid payment answer with one entry
    per `ManaType` row, each naming one of that row's `manaColors`; what it
    does when the board cannot pay the combination is an open point.
  - Leyline: works out with Forge which combinations of the rows' choices
    the board can pay when it offers the cast. A well-formed answer outside
    them is refused with `IllegalRequest` reason `UnpayableCost`. This covers
    activated and mana abilities too. The life chosen for symbols must be
    payable together with the life the cost itself names. The cast
    stays pending with no land tapped, and the same rows are asked again in
    a fresh request. No answer is refused when the spell may be reduced at
    payment (convoke, improvise, delve, assist, waterbend, emerge, offering)
    or past six rows.
    An unpayable answer to the second request goes on to payment, which
    rolls the cast back as any failed payment does, so an automated answerer
    that repeats itself cannot loop.
  - Owner: `DeferredCastCostPlanMaterializer.payableChoices`, `HybridManaChoices.canPayLife`, `DeferredCastWindowRuntime.admitHybrid`, `DeferredCastCostInteractionHandler.onCastingTimeOptions`
- **`compat`** — [Open points](prompts/CastingTimeOptionsReq.md#open-points), unpayable alternative-cost branches
  - Contract: open; whether a `ChooseOrCost` row lists a branch the player
    cannot pay is unknown.
  - Leyline: lists only the branches `ActionAvailability.canExecute` does
    not prove unaffordable; with one such branch, the row holds that branch
    alone.
  - Owner: `DeferredCastCostPlanMaterializer`
- **`compat`** — [Value of X](prompts/CastingTimeOptionsReq.md#families)
  - Contract: the value of X is a `ChooseX` row with `numericInputReq` in a
    `CastingTimeOptionsReq` with prompt `51`.
  - Leyline: asks for X with a standalone `NumericInputReq` in the cost-X
    shape (`ChooseX`, prompt `51`) and never sends a `ChooseX` row.
  - Owner: `PlayerController.announceRequirements`

#### ChooseStartingPlayerReq

- **`diverges`** — [ChooseStartingPlayerReq.candidates](prompts/ChooseStartingPlayerReq.md#ChooseStartingPlayerReq.candidates)
  - Contract: the candidate seats are listed as `[1, 2]`.
  - Leyline: lists them as `[2, 1]`.
  - Owner: `LifecycleMessageMaterializer`

#### DeclareAttackersReq

- **`diverges`** — [DeclareAttackersReq.selected-single-row](prompts/DeclareAttackersReq.md#DeclareAttackersReq.selected-single-row)
  - Contract: a declared creature appears in exactly one row, the selected
    one.
  - Leyline: keeps every alternative row of a declared creature that has
    Enlist or Exert, so the request shows the selected row beside the
    creature's other rows.
  - Owner: `RequestBuilder.buildDeclareAttackersReq`
- **`compat`** — [Attack costs](prompts/DeclareAttackersReq.md#attack-costs) outside the plain mana case
  - Leyline quotes and pays the whole declaration for generic-mana taxes
    with one active player. Mixed and shared-turn costs retain Forge's
    per-attacker payment.
  - Owner: `RequestBuilder.buildDeclareAttackersReq`, `PlayerController.payAttackCosts`
- **`compat`** — [Open points](prompts/DeclareAttackersReq.md#open-points), attack alternatives other than Enlist
  - Contract: unknown which `alternativeGrpId` other alternatives use.
  - Leyline: offers Exert as an extra attacker row whose `alternativeGrpId` is
    Exert's keyword ability ID, in the Enlist row layout.
  - Owner: `RequestBuilder.buildDeclareAttackersReq`

- **`compat`** — [DeclareAttackersReq.resp-auto](prompts/DeclareAttackersReq.md#DeclareAttackersReq.resp-auto), no recipient named
  - Contract: `autoDeclare=true` names its `autoDeclareDamageRecipient`.
  - Leyline: without one, attacks the only opponent, or the only player the
    request offered if every attacker may attack them; otherwise it refuses
    the response.
  - Owner: `RuntimeCombatWindow`
- **`diverges`** — [DeclareAttackersReq.must-attack-rows](prompts/DeclareAttackersReq.md#DeclareAttackersReq.must-attack-rows)
  - Contract: before any declaration, `attackers` holds only the creatures
    that must attack, each with `mustAttack`, and `AttackWarnings` names them.
  - Leyline: lists every creature that can attack from the start, with
    `mustAttack` on the required ones. While `canSubmitAttackers` is false,
    `AttackWarnings` names the required creatures whose requirement the
    current declaration does not meet. A creature is required when every best
    legal attack meets its requirement, so one that could attack only by
    paying a cost, or that another could replace under an attacker maximum,
    is neither marked nor named. A creature that must attack because a
    selected creature attacks (Viashino Bey) is marked, and named, from that
    selection until it attacks too, unless an attacker maximum could be filled
    without it. Marks can therefore change between echoes.
  - Owner: `RequestBuilder.buildDeclareAttackersReq`, `AttackRequirements`
- **`compat`** — [Open points](prompts/DeclareAttackersReq.md#open-points), a requirement about whom to attack
  - Contract: unknown how a request says that a creature must attack one
    player (encore) or a player other than one (goad).
  - Leyline: the `attackers` row of a creature that must attack offers only
    the recipients that meet its requirement; its `qualifiedAttackers` row
    keeps every legal one. `selectedDamageRecipient` may name a recipient
    outside the offer, and the creature then has an entry in `AttackWarnings`
    while the declaration cannot be submitted.
  - Owner: `RequestBuilder.buildDeclareAttackersReq`, `AttackRequirements`

- **`diverges`** — [DeclareAttackersReq.must-attack-submit](prompts/DeclareAttackersReq.md#DeclareAttackersReq.must-attack-submit)
  - Contract: a submit that leaves out a creature that must attack is refused
    with `IllegalRequest` and a fresh request.
  - Leyline: never answers `SubmitAttackersReq` with `IllegalRequest`; it
    hands the declaration to the engine.
  - Owner: `CombatHandler.submitAttackers`

#### DeclareBlockersReq

- **`compat`** — [Open points](prompts/DeclareBlockersReq.md#open-points), a requirement on each creature
  - Contract: unknown how a request shows an attacker that every able creature
    must block, or a creature that must block any attacker if able.
  - Leyline: each such creature's row carries `mustBlock`, also while it blocks
    as required. While the engine would refuse the declaration,
    `blockWarnings` names each creature that still has to block as `MustBlock`
    with `warningPromptId` 125, and the attacker they all must block as
    `MustBeBlockedByAll` with 121. An attacker that any one creature may block,
    or only one creature must, is named as `MustBeBlocked` alone.
  - Owner: `RequestBuilder.buildDeclareBlockersReq`, `BlockRequirements`
- **`compat`** — [Open points](prompts/DeclareBlockersReq.md#open-points), a restriction on the blockers as a group
  - Contract: unknown how a request shows a creature that can't block without
    others, or a limit on how many creatures may block.
  - Leyline: `hasRestrictions` is set while such a restriction applies. A
    creature that can't block alone, needs two others or needs one with greater
    power is named as `CannotBlockAlone` with `warningPromptId` 119 while the
    declaration lacks them. Over a limit, each creature beyond it is named by a
    warning with no type and no prompt.
  - Owner: `RequestBuilder.buildDeclareBlockersReq`, `BlockRestrictions`
- **`compat`** — [DeclareBlockersReq.must-block-rows](prompts/DeclareBlockersReq.md#DeclareBlockersReq.must-block-rows), an effect that makes one creature block
  - Contract: every unassigned row that offers an attacker that must be
    blocked carries `mustBlock`.
  - Leyline: when an effect tells one creature to block the attacker, only that
    creature's row carries it, so the player can see which one must block.
  - Owner: `RequestBuilder.buildDeclareBlockersReq`, `BlockRequirements`
- **`diverges`** — [DeclareBlockersReq.must-block-submit](prompts/DeclareBlockersReq.md#DeclareBlockersReq.must-block-submit)
  - Contract: a submit that leaves a block requirement unmet is refused with
    `IllegalRequest` and a fresh request.
  - Leyline: hands the declaration to the engine. For a rejected combined team
    block, the next request echoes `IllegalRequest` for the prior submit with
    `InvalidOptionSelection`, drops the rejected assignments and keeps any
    unrelated editable draft assignments. Per-seat drafts do not warn about
    restrictions that apply to the final combined block.
  - Owner: `CombatHandler.onDeclareBlockers`
- **`compat`** — [Open points](prompts/DeclareBlockersReq.md#open-points), a blocker with `maxAttackers` above `1`
  - Contract: the row shape once such a blocker blocks, and the response
    shape that adds an attacker, are not yet known.
  - Leyline: sets `maxAttackers` from the engine (any number of creatures:
    every attacker it can legally block; otherwise one plus its additional
    blocks). An assigned row lists its attackers in
    `selectedAttackerInstanceIds` and, while it may block more, the other
    legal attackers in `attackerInstanceIds`. A response row names the
    blocker's whole selection, except that a row naming one attacker the
    blocker does not block yet adds it while there is room; a declaration
    over `maxAttackers` is refused.
  - Owner: `RequestBuilder.buildDeclareBlockersReq`, `RuntimeCombatWindow.nextBlockers`

#### DistributionReq

- **`diverges`** — [DistributionReq.resp-bounds](prompts/DistributionReq.md#DistributionReq.resp-bounds)
  - Contract: a response whose total falls outside the allowed amount is not
    applied.
  - Leyline: sums the response amounts as `Int`, so amounts near the `Int`
    limit can wrap to the allowed total and be applied.
  - Owner: `MatchDistributionInteractionRuntime.validate`
- **`compat`** — [DistributionReq.prompt](prompts/DistributionReq.md#DistributionReq.prompt), [DistributionReq.resp-bounds](prompts/DistributionReq.md#DistributionReq.resp-bounds), [DistributionReq.targets](prompts/DistributionReq.md#DistributionReq.targets), [DistributionReq.target-spec](prompts/DistributionReq.md#DistributionReq.target-spec), divided prevention
  - Contract: the prompt names damage (`2234`) or counters (`4051`); no
    prompt is known for dividing prevention.
  - Leyline: divided prevention uses the damage prompt `2234`. Prevention
    divided while casting (Remedy) follows the damage lifecycle. A shield
    divided among the recipients of damage dealt at once (CR 615.7, Harm's
    Way) is asked while the damage is dealt: `targetIds` are the players and
    permanents dealt damage that the shield applies to (not chosen targets),
    `minPerTarget` is `0`, `allowCancel` is `No`, the `CardId` parameter and
    `sourceId` name the card that created the shield, and no `TargetSpec` is
    published. A recipient's share may not exceed the damage it takes; the
    request has no field for that cap, so a larger share is refused and the
    request stays open. A shield that covers all the damage is applied without
    a request. A timeout splits the shield evenly within the caps, and so does
    an empty `DistributionResp` to any division with no per-target minimum, the
    answer Leyline's automated players send because they cannot see the caps;
    that empty answer is accepted though its total is outside the allowed
    amount.
  - Owner: `ClientGuiGame.divideShield`, `DistributionWindowMaterializer`, `MatchDistributionInteractionRuntime.validate`
- **`compat`** — [DistributionReq.determined](prompts/DistributionReq.md#DistributionReq.determined), triggered abilities
  - Contract: no reference shows whether a triggered ability's division can
    be cancelled.
  - Leyline: a triggered ability's request sends `allowCancel` `No` without
    undo and refuses `CancelActionReq`, since the trigger must go on the
    stack. A settled division (one target, or one each) is asked with
    `minAmount` = `maxAmount` = the amount, and Forge's allocation stands.
  - Owner: `ClientGuiGame.requestTargetDivision`, `DistributionWindowMaterializer`, `MatchDistributionInteractionRuntime`

#### GroupReq

- **`partial`** - [Library arrangement bracket](annotations/MultistepEffectStarted.md).
  The scry and surveil GroupReq lifecycle publishes the pair for the chooser and
  its observers. Automated arrangements without a GroupReq still lack a
  pre-arrangement publication. Learn and other subcategories remain separate.

- **`diverges`** — [GroupReq.source-card](prompts/GroupReq.md#GroupReq.source-card)
  - Contract: for scry and surveil, the `CardId` parameter names the source
    card.
  - Leyline: sends the `CardId` parameter with no value.
  - Owner: `GroupingWindowMaterializer`
- **`compat`** — [Piles](prompts/GroupReq.md#uses), prompt
  - Contract: the prompt ID of a piles request is specific to the effect.
  - Leyline: uses `11283` and `13392` for the effects the reference names,
    and `11320` for every other piles request.
  - Owner: `GroupingWindowMaterializer`

#### IntermissionReq

- **`diverges`** — [IntermissionReq.draw-result](prompts/IntermissionReq.md#IntermissionReq.draw-result)
  - Contract: a draw uses `intermissionPrompt` `28` with no parameters, no
    `winningTeamId`, and offers only the hand reveal.
  - Leyline: sends a draw with `intermissionPrompt` `27`, a `WinningTeamId`
    parameter of `0`, and both options.
  - Owner: `BundleBuilder.prepareGameOverBundle`

#### NumericInputReq

- **`diverges`** — [NumericInputReq.effect-amount](prompts/NumericInputReq.md#NumericInputReq.effect-amount) *(provisional statement)*
  - Contract: a number chosen by a resolving effect uses
    `NumericInputType_ChooseAnyAmount` and a prompt specific to the effect.
  - Leyline: sends the type, but always with prompt `51`. Numbers asked
    outside a resolution have the same shape: how often to pay multikicker,
    replicate or squad, the cards to exile for a March spell, and the mana
    another player pays for a spell with assist, which goes to the helping
    player. An announced variable for which Forge has no title goes out as
    `NumericInputType_ChooseX` (Taste of Paradise).
  - Owner: `BlockingInteractionMaterializer.numeric`, `LifeBidding`, `PlayerController.announceRequirements`
- **`diverges`** — [NumericInputReq.source-card](prompts/NumericInputReq.md#NumericInputReq.source-card)
  - Contract: the outer prompt carries exactly one parameter, the `CardId`.
  - Leyline: every `NumericInputType_ChooseAnyAmount` request adds a second
    parameter, `instruction` (`NonLocalizedString`), with Forge's question,
    for clients that show it. An announced mana X remains `ChooseX`.
    The Forge-text presentation also uses `instruction` for a positive
    reduction, in generic mana of the X cost. Native presentation of X
    retains just `CardId`, as the contract requires. Casts use Forge's
    payable maximum when it is known and above the minimum. Activated
    abilities use a known payable maximum. If the mana bound narrows an
    existing choice to one value, that value remains explicit in the
    prompt. An unknown quote preserves the existing range.
  - Owner: `PlayerController`, `LifeBidding`, `BlockingInteractionMaterializer.numeric`

#### OptionalActionMessage

[The prompt catalog](../../engine/prompts.json) generates `PromptIds` and
`OptionalPromptCatalog`. It binds every `OPTIONAL_*` entry as a count, a
recipient or a question without a second argument. For example, a
+1/+1 counter offer uses a positive count on the source, returning a
blocked creature names the recipient, and a search needs no extra argument.
`OptionalActionPrompts` selects the question. `BlockingInteractionMaterializer`
writes its parameters and recipients ([ADR 0024](../decisions/0024-share-optional-prompt-meanings.md)).

For [optional normal untap](prompts/OptionalActionMessage.md#optional-normal-untap),
`PlayerController.chooseBinary` routes Forge's `UntapOrLeaveTapped` decision
through `OptionalActionGate`. Forge untaps on acceptance and leaves the
permanent tapped on decline. When the seat has a failsafe, a timeout uses
Forge's supplied default. Ordinary untaps need no answer. Restricted untap
selections and the choices in tap-or-untap effects keep their existing routes.

For [Explore](prompts/OptionalActionMessage.md#explore), `ConfirmActionPlanner`
uses `OptionalActionPrompts` to ask prompt `115`: put the revealed nonland
into your graveyard or keep it on top of your library. The optional-action
gate keeps the existing answer path and declines on timeout. A resolving
ability uses its stack object and that object's parent; a resolving spell
or replacement uses the source card. The revealed card is the second
parameter and sole recipient, with `ZoneTransfer` and `Explore` hints.

- **`compat`** — [Prompt](prompts/OptionalActionMessage.md#prompt), optional life payment
  - Leyline: asks only if Forge allows the player to pay. Declining or a
    refused payment takes the unpaid branch. An entering land gets its
    replacement preview only when the payment question is asked.
  - Owner: `CostPaymentCoordinator.payOptionalLife`, `OptionalActionGate`
- **`compat`** — [Prompt](prompts/OptionalActionMessage.md#prompt), an entering land the card catalog has no row for
  - Leyline: asks the same pay-life prompt without the `ReplacementEffect`
    row and the preview of the entering land, and records a `MissingLabel`
    prompt option gap. No current card is known to reach this.
  - Owner: `BundleBuilder.optionalInteractionBundle`
- **`diverges`** — [OptionalActionMessage.ability-source](prompts/OptionalActionMessage.md#OptionalActionMessage.ability-source)
  - Contract: when the optional effect belongs to a resolving ability,
    `sourceId` is that ability on the stack and the first `CardId`
    parameter is its source card.
  - Leyline: sets `sourceId` and the `CardId` parameter both to the host
    card, so the ability on the stack is not named. The exception is a
    resolving ability's Explore choice: `sourceId` is the ability on the
    stack and the first `CardId` parameter is its parent. A resolving
    ability's unless cost of counters on its source, such as Fabricate,
    also names the stack ability, but has no prompt.
  - Owner: `OptionalActionGate`, `BlockingInteractionMaterializer`
- **`diverges`** — [OptionalActionMessage.source-card](prompts/OptionalActionMessage.md#OptionalActionMessage.source-card)
  - Contract: the first `CardId` parameter equals `sourceId` when `sourceId`
    names a card.
  - Leyline: the command-zone request (prompt `144`) sets `sourceId` to the
    commander it names, while its first `CardId` parameter is `0` as
    `commander-parameters` requires. What that request's `sourceId`
    identifies is an open point on the page.
  - Owner: `BlockingInteractionMaterializer.commanderOptional`
- **`diverges`** — [OptionalActionMessage.commander-accept](prompts/OptionalActionMessage.md#OptionalActionMessage.commander-accept)
  - Contract: accepting the request renames the recipient into the command
    zone.
  - Leyline: for a commander exiled from the battlefield, the exile is not
    yet published when the prompt is built, so the request names a separate
    instance shown in exile. The answer deletes that instance and the move
    to the command zone renames from another id. A commander that died or
    was sacrificed is renamed from the recipient.
  - Owner: `BlockingInteractionMaterializer.commanderOptional`, `BundleBuilder.commanderPromptCleanup`
- **`compat`** — [Open points](prompts/OptionalActionMessage.md#open-points)
  - Leyline: also sends prompt `144` for a commander a replacement would put
    into a hand or a library, naming a separate instance shown in that zone
    until the answer.
  - Owner: `BlockingInteractionMaterializer.commanderOptional`
- **`compat`** — [Prompt](prompts/OptionalActionMessage.md#prompt)
  - Contract: the prompt ID is specific to the optional effect.
  - Leyline: chooses the prompt from the Forge effect or cost shape, never by
    card, and only where the prompt's text is true for every card with that
    shape (`PromptIds.OPTIONAL_*`). An optional trigger with a cost is asked
    by that cost. A trigger whose effect happens only if its decider pays
    ("you may pay 1 life. If you do, ...") is asked once, at that payment,
    with no confirm before it. IDs marked *unconfirmed* are not yet confirmed for that
    effect. A count or a second card the prompt names is its second `CardId`
    parameter.
    - Search your library for a basic land card, basic land cards, a creature
      card, any one card: `1250`, `1235`, `2545` *unconfirmed*, `11038`
      *unconfirmed*.
    - Mill one to four cards: `8891`, `6030`, `6031`, `9114`; more: `14697`
      with the count.
    - Draw one or two cards: `1001`, `2447` *unconfirmed*; more: `6356` with
      the count. A draw cost only when the payer draws.
    - Pay 1 to 3 life: `3003`, `2233`, `2248`; more: `8167` *unconfirmed* with
      the count.
    - Gain 1 to 3 life: `1056`, `1191`, `1955`, all *unconfirmed*; more:
      `13172` with the count.
    - Pay {E} or {E}{E}: `1151`, `1150`.
    - Put +1/+1 counters on itself: `1402`; more than one: `6378`
      *unconfirmed* with the count.
    - Sacrifice itself: `12211` with the card. Dreamcatcher, whose trigger
      is asked this way, is not in the Arena client's card data, so no card
      that head can show is asked it through a trigger: an accepted limit.
    - Discard your hand, as an effect or a cost: `8606`, confirmed on the
      Arena head (Balin, Loremaster: "Discard your hand?" with Decline and
      Take Action).
    - Pay mana, such as an optional {X}: `1159`.
    - Copy a spell, an ability, either: `1215` *unconfirmed*, `15175`, `9117`
      *unconfirmed*.
    - Exile the top card of your library: `13207`.
    - Reveal the one card looked at: `3893`. The first parameter names the
      source card. The second and the sole recipient name the preview card
      Forge supplied. A blind reveal has no preview and no specific prompt.
      Reveal cards from the top of your library: `13399`.
    - Return target creature, artifact or any card from your graveyard to
      your hand: `1063`, `1860` *unconfirmed*, `1355` *unconfirmed*.
    - Tap or untap one target: `13947` or `11874` with the target; for "tap or
      untap", the one that changes the target.
    - Move the one card an effect names, without targeting: exile it (not
      from a library), `2217`; put it into its owner's graveyard when that is
      the deciding player, `1759`; return it from the battlefield to its
      owner's hand, `3641` for itself or `7018` for another card; each with
      that card. All four confirmed on the Arena head (Koh, the Face
      Stealer; Traveling Botanist; Dovin's Acuity; Grazilaxx, Illithid
      Scholar).
    - Transform itself: `12344` with the card, confirmed on the Arena head
      (Vincent Valentine).
    - Repeat the process an effect may repeat: `9773`, confirmed on the
      Arena head (Ad Nauseam: "Repeat this process?").
    - Return this card from the graveyard to the battlefield instead of
      learning: `8328`, confirmed on the Arena head (Retriever Phoenix:
      "Return Retriever Phoenix to the battlefield instead of learning?");
      its text names the one card with that replacement.
  - Leyline: every other optional effect is sent without a prompt, as
    [no-prompt](prompts/OptionalActionMessage.md#OptionalActionMessage.no-prompt)
    allows, among them Fabricate, the copy-as-it-enters choice, other optional
    replacements, an optional repeat for each player and an optional static
    application.
  - Owner: `OptionalActionPrompts`, `ConfirmActionPlanner`, `PlayerController.confirmTrigger`, `PlayerController.confirmPayment`, `BlockingInteractionMaterializer`

#### OrderReq

- **`absent`** — [Battlefield ordering](prompts/OrderReq.md#uses)
  - Contract: cards an effect puts onto the battlefield together are ordered
    with an `OrderReq` using prompt `91`.
  - Leyline: sends `OrderReq` only for the top and bottom of a library.
  - Owner: `OrderWindowMaterializer`

#### PayCostsReq

- **`compat`** — [PayCostsReq.exile-count](prompts/PayCostsReq.md#PayCostsReq.exile-count)
  - Leyline carries the exact Forge selector into the payment window for
    `Card`, `Card.Other`, `Creature` and `Creature.Other`. Other selectors,
    ranges and unmapped counts get neutral prompt `23`. Forge supplies the
    selection bounds and candidates.
  - Owner: `PlayerController`, `TargetingCoordinator`, `OneShotPayCostsWindowCapture`, `OneShotPayCostsMaterializer`, `PromptChoices.graveyardExile`

- **`compat`** — [PayCostsReq.attack-cost](prompts/PayCostsReq.md#PayCostsReq.attack-cost): the shared
  mana window asks for a plain attack tax after submission, then returns to
  declaration if the full payment cannot be made or the player aborts.
  The window offers only mana activations it can take back. If a source may
  fire a tap or mana trigger, including a trigger its own tap could enable,
  has production Forge marks as non-undoable, or would open its own mana
  payment, it is not offered here. Existing mana in
  the pool remains usable; cancelling does not refund sources activated
  outside the window. Without an auto-pay
  offer, a player can still try the mana abilities listed in the request.
  If none are offered, the player can cancel, change the recipients or
  attackers, or submit no attack when legal. Mana normally empties before
  this step (CR 500.4); earlier mana is only useful if it actually remains.
  Non-reversible mana sources are tracked in #1875.
  - Owner: `PlayerController.payAttackCosts`, `MatchManaSourcePaymentRuntime`
- **`compat`** — [Mana payment](prompts/PayCostsReq.md#mana-payment) for ordinary mana costs
  - Contract: a mana payment can be a `PayCostsReq` offering mana abilities
    as `Activate_Mana` steps, pool mana and `autoTapActionsReq` solutions,
    answered by `PerformAutoTapActionsResp` or one `PerformActionResp` step.
  - Leyline: pays ordinary mana costs automatically and never sends a
    mana-payment `PayCostsReq` for them. The priority action's
    `autoTapSolution` is a translation of Forge's payment plan for the
    displayed cost, the payment Leyline makes if the state does not change.
    Every active cast carries one when Forge's plan pays it, on every cast
    path (alternative costs, other faces, doors, other zones), for the cost
    of the ability the action submits; a free cast carries none;
    execution plans again with Forge and does not read the echoed solution.
    Forge counts the pending activation when quoting discounts limited by
    activations this turn. An unaffordable non-mana activation appears in
    `inactiveActions` with its adjusted cost.
    The payment can still differ after hand taps or floated mana, after a
    cost change (targets, X, optional or additional costs), or when the
    player chooses a payment-time reduction (convoke, improvise, delve,
    waterbend, offering, emerge or assist; see
    [ADR 0007](../decisions/0007-displayed-cost-and-controller-contexts.md)).
    It sends the mana family only for convoke, improvise and waterbend, as
    `Make_Payment` steps, and for an optional payment while an ability
    resolves (see `PayCostsReq.resolving-optional` below), which offers the
    payer's mana abilities as `Activate_Mana` steps with floating mana. Convoke,
    improvise and waterbend offer the player's other untapped mana sources
    the same way. Every request offers only abilities whose cost is the
    source's own tap, its own sacrifice or mana, and only those whose mana can
    pay part of what is left or that Forge's plan uses; a source that
    sacrifices itself, such as a Treasure, is offered only when the plan uses
    it. A helper already chosen does not pay an offered ability's own mana cost, and a
    source used for one is no longer a helper. Forge activates the chosen ability with the colour the player picked,
    and its mana floats; the next request asks for what the floating mana leaves, and floating mana that pays the rest ends the
    payment, as the helper that pays the last symbol does. A convoke, improvise
    or waterbend payment that floating mana already covers
    is not asked for; an optional payment still is.
    A waterbend request offers no further `Make_Payment` once as many
    permanents are chosen as Forge lets help pay; mana pays the rest.
    A reply that the open payment cannot take (a card it does not offer, one
    already chosen, or an older `gameStateId`) pays nothing: Leyline sends
    `IllegalRequest` and then the same payment again. A reply whose `respId`
    names an earlier request gets `IllegalRequest` alone.
    Cancelling convoke, improvise or waterbend takes the spell or ability
    back with no candidate tapped, whatever is left to pay. Forge untaps a
    source activated during the payment when it can undo the activation; a
    source it cannot undo (a sacrificed Treasure, a pain land, a tap that
    triggers something) stays used and its mana floats. A request that would offer no
    action while mana pays the rest is not sent, as the client could only
    cancel it: Forge pays with the source the request cannot offer (one that
    costs life, or a chosen Eldrazi Spawn that is then sacrificed).
    When a mana payment fails, automatic or one of those families, Leyline rolls the action back, sends `IllegalRequest` reason
    `UnpayableCost` echoing the `PerformActionResp` that chose the action to
    the acting seat, and publishes the same action window again.
  - Owner: `ManaSourcePaymentMaterializer`, `ManaSourcePaymentHandler`, `ActionMapper`, `ActionManaCosts`, `MatchCutCoordinator.publishUnpayableCost`
- **`partial`** — [PayCostsReq.auto-tap-index](prompts/PayCostsReq.md#PayCostsReq.auto-tap-index)
  - Contract: a mana payment can propose `autoTapActionsReq` solutions that
    the client accepts with `PerformAutoTapActionsResp`.
  - Leyline: convoke, improvise and waterbend requests carry one solution, Forge's
    plan for the rest of the cost without the cards already chosen; an optional payment carries Forge's plan
    for the whole cost. Each step names an offered action, as the client applies no plan with any other step. A step that taps a
    candidate for one mana its payment pays names the candidate's
    `Make_Payment` ability and payment option, that option's mana without
    the `FromCreature` spec, the shape of a convoke step in Arena's own
    plans. A plan with any other step is dropped: one on a source the
    request does not offer, or a candidate step that made other mana (two mana, or a
    colour a coloured symbol needs that the candidate does not pay).
    Every mana in the request's actions carries a `manaId` of its own, and
    each step carries the payment option of the action it names, `manaId`
    included, the option that makes the step's mana when one does. The
    client answered no plan whose offered ids repeated and whose step named
    an id no option carried; which of the two it refuses alone is untested.
    `PerformAutoTapActionsResp` ends the payment and Forge pays the rest, as
    after `Pass`. When a convoke or improvise request has no solution, the
    copilot answers `Pass` when Forge can pay the rest with mana, without a
    {T} ability of the cards already chosen. Otherwise it answers with the
    offered `Make_Payment` of a permanent Forge's AI taps, one request at a
    time, and cancels when Forge finds no way to pay. A waterbend request
    that mana cannot finish is cancelled.
    For an optional payment it passes on whether Forge's AI pays, and declines,
    marked as a default, when Forge's AI gives no answer.
  - Owner: `ManaSourcePaymentWindowCapture`, `ManaSourcePaymentMaterializer`, `ManaSourcePaymentHandler`, `PromptDecisionAdvisor`, `ForgeAiPolicy`
- **`diverges`** — [PayCostsReq.select-threshold](prompts/PayCostsReq.md#PayCostsReq.select-threshold), collect evidence
  - Contract: a total-weight cost carries the threshold in `minSel`, sets
    `maxSel` to `2147483647`, and leaves `minWeight` at the signed 32-bit
    minimum.
  - Leyline: sends collect evidence with the threshold in `minWeight` and
    the selection-count range in `minSel` and `maxSel`.
  - Owner: `OneShotPayCostsMaterializer.payCostsRequest`
- **`partial`** — [PayCostsReq.select-threshold](prompts/PayCostsReq.md#PayCostsReq.select-threshold), total-power tap costs
  - Contract: the payment selection carries the required total power and each
    candidate's contribution.
  - Leyline: uses weighted `PayCostsReq` for totals 1 through 6. Totals 5
    and 6 use prompts `9082` and `9034`; native runtime selection of those
    IDs is unconfirmed. Unmapped totals, including Crew 8, use an unweighted
    compatibility selection (or take the sole candidate); Forge still checks
    whether the chosen creatures can pay.
  - Owner: `TapPaymentDescriptor`, `OneShotPayCostsMaterializer`
- **`diverges`** — [PayCostsReq.effect-prompt](prompts/PayCostsReq.md#PayCostsReq.effect-prompt), costs of activated abilities other than tap payments
  - Contract: the `CardId` parameter names the spell or ability being paid
    for, which for an activated ability is the ability on the stack.
  - Leyline: when the cost route supplies no prompt source, as for a
    sacrifice or graveyard-exile cost, the parameter names the card the
    ability belongs to. Spells and tap payments name the right object.
  - Owner: `OneShotPayCostsWindowCapture.freezePromptSource`
- **`compat`** — [Counter gathering](prompts/PayCostsReq.md#counter-gathering), amounts, spells and mixed kinds
  - Contract: the request is grounded for two +1/+1 counters paid for an
    ability. The response gives an amount per source and names no counter
    kind; how a kind is chosen is an
    [open point](prompts/PayCostsReq.md#open-points).
  - Leyline: sends the same request for every other amount and counter kind
    and for spells, with the spell as `destinationId`. A cost of X counters
    asks for X first and then sends the exact amount. When the cost accepts
    any kind, asks for one counter's kind at a time with a `SelectNReq`, which
    cannot be cancelled, while the source still holds several kinds and more
    counters than it still owes.
  - Owner: `CostDecision`
- **`partial`** — [PayCostsReq.resolving-optional](prompts/PayCostsReq.md#PayCostsReq.resolving-optional),
  [PayCostsReq.resolving-no-yes-no](prompts/PayCostsReq.md#PayCostsReq.resolving-no-yes-no), mixed and announced costs of "you may pay" triggers, and triggers another player decides
  - Contract: an optional mana payment while an ability resolves ("unless
    pays", "you may pay", ward) is a mana-payment `PayCostsReq` with prompt
    `11` and `allowCancel=Continue`, with no yes-or-no question first.
  - Leyline: sends that request for a single mana cost an effect lets a
    player pay to prevent it ("unless pays", ward, cumulative upkeep), and
    for a trigger whose own cost is mana alone ("you may pay {2}. If you
    do, …", extort), whose `manaCost.objectId` is the trigger. A trigger
    whose amount the player announces (`{X}`, "up to three times") first
    asks whether to pay with an `OptionalActionMessage`, then the amount,
    then sends the request. A trigger whose cost adds another part to the
    mana ("pay {1} and sacrifice an artifact") still asks with an
    `OptionalActionMessage` and pays the mana by auto-tapping. When a
    player other than the trigger's controller decides (Dance of the Dead
    on a creature an opponent controls), that player gets the
    `OptionalActionMessage` and the controller then gets the request, as
    Forge charges the controller.
  - Owner: `CostPaymentCoordinator`, `PlayerController.applyManaToCost`, `PlayerController.confirmTrigger`

#### SearchFromGroupsReq

- **`compat`** — [Request prompt](prompts/SearchFromGroupsReq.md#request)
  - Contract: the prompt ID is specific to the search effect.
  - Leyline: uses `3713` for every grouped search.
  - Owner: `SearchWindowMaterializer`
- **`compat`** — [Request](prompts/SearchFromGroupsReq.md#request)
  - Contract: the legal cards are split into groups; the request when one
    group has no legal card is an
    [open point](prompts/SearchFromGroupsReq.md#open-points).
  - Leyline: sends an ordinary SearchReq when one group has no legal card. A
    card that qualifies for both groups also gets an ordinary SearchReq, so the
    request never breaks `SearchFromGroupsReq.disjoint-groups`.
  - Owner: `GroupedSearchClassifier`
- **`compat`** — [SearchFromGroupsReq.resp-across-groups](prompts/SearchFromGroupsReq.md#SearchFromGroupsReq.resp-across-groups)
  - Contract: rows from several groups answer a request no group can satisfy
    alone.
  - Leyline: a grouped request carries the `minFind` the server enforces,
    and the server applies one row only. The copilot answers
    such a request from Arena with one row per group.
  - Owner: `MatchSearchInteractionRuntime`, `DefaultDecisions.groupedSearch`

#### SearchReq

- **`diverges`** — [Prompt](prompts/SearchReq.md#prompt)
  - Contract: a second `CardId` parameter, when present, carries a number the
    instruction uses; it is not a seat.
  - Leyline: always sends a second `CardId` parameter holding the searched
    player's seat ID.
  - Owner: `SearchWindowMaterializer`
- **`compat`** — [Prompt](prompts/SearchReq.md#prompt)
  - Contract: the prompt ID is specific to what is sought.
  - Leyline: chooses the prompt from what is sought alone, so a typecycling
    search, a tutor to the hand and a search onto the battlefield are titled
    alike. A search for one land type uses that type's prompt where one is
    grounded: `11626` an Island card, `3926` a Swamp card, `5595` a Mountain
    card, `5388` a basic Plains card. Otherwise it uses `1065` ("Search for a
    basic land card.") for a basic land search, basic landcycling included,
    `1305` ("Search for a creature card.") for a creature search and `1030`
    ("Search for a card.") for every other search. A narrower search (a named
    card, a mana value, a land type without a grounded prompt) gets the
    broadest of these that stays true.
  - Owner: `SearchShape.promptId`
- **`compat`** — [Request](prompts/SearchReq.md#request)
  - Contract: how a search of several zones is offered is an
    [open point](prompts/SearchReq.md#open-points).
  - Leyline: a library search that may find several cards and also searches
    the same player's graveyard or hand (Memoricide) is one SearchReq.
    `zonesToSearch` names the library and each other zone holding a legal
    card; `itemsToSearch` lists every card in those zones. A search over the
    same zones that finds one card at a time is not covered.
  - Owner: `SearchWindowCapture`, `SearchWindowMaterializer`

#### SelectCountersReq

- **`absent`** — [SelectCountersReq](prompts/SelectCountersReq.md), the entity
  - Leyline: asks for an optional removal with an `OptionalActionMessage`, then,
    when the object has more than one kind of counter, with a
    [named label choice](#named-label-choice) of the kind. The labels are
    Forge's internal names, such as `M1M1` (#1731).
  - Owner: `PlayerController`

#### SelectFromGroupsReq

- **`absent`** — [SelectFromGroupsReq](prompts/SelectFromGroupsReq.md), the entity
  - Leyline: a choice for several roles is asked as Forge asks it, one role at
    a time.

#### SelectNReq

`TargetingCoordinator` determines whether a Dig effect sends the selected
cards from the chooser's library into their hand. `SelectNEnvelope` uses that
fact and the fixed selection bounds to choose the
[one- or two-card prompt](prompts/SelectNReq.md#SelectNReq.library-pick-to-hand).
Other Dig choices use the general choose-a-card prompt.

- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), a dungeon or room the card catalog has no row for
  - Leyline: asks for the dungeon or room by name, with
    `idType=PromptParameterIndex`, when any option lacks a row, and records a
    `MissingLabel` prompt option gap. No current card is known to reach this.
  - Owner: `StaticChoiceCoordinator.catalogChoice`
- **`compat`** — [The Ring Tempts You](mechanics/TheRingTemptsYou.md#lifecycle), bearer selection
  - Leyline: uses the general creature resolution choice when several bearers are eligible.
  - Owner: `ChooseSingleEntityPlanner`

- **`diverges`** — [SelectNReq.trigger-order-pick](prompts/SelectNReq.md#SelectNReq.trigger-order-pick) *(provisional statement)*
  - Contract: each picked ability goes onto the stack before the next request.
  - Leyline: every ability being ordered stays in the Pending zone until the
    last pick; then each moves to the stack as the game places it, in the
    chosen order. One that cannot be placed, such as a trigger with no legal
    target, is deleted from Pending. A response that selects several
    abilities places them in the order given. An unanswered request leaves
    the order to the game.
  - Owner: `PlayerController.orderSimultaneousSa`, `StaticChoiceCoordinator.orderTriggers`
- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), `OrderArbitraryAlways`
  - Contract: unknown how `OrderArbitraryAlways` differs from `OrderArbitraryOnce`.
  - Leyline: treats both as an automatic order for the current request only,
    and asks again for the next batch of simultaneous triggers.
  - Owner: `MatchStaticChoiceInteractionRuntime`
- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), a choice among cards outside the game
  - Contract: unknown which outer prompt, `sourceId` and value domain a
    spellbook draft carries.
  - Leyline: the candidates have no object, so it asks a `Resolution` choice
    with `listType=Dynamic`, `idType=CardGrpId` and the candidates' grpIds in
    `ids`, under the choose-type outer prompt. Like the dungeon choice, the
    `sourceId` is the resolving stack object: a triggered ability's instance
    (Adaptive Armorer, Brood Astronomer) or the resolving spell's card. Two
    candidates with one definition fall back to the unclassified choice.
  - Owner: `TargetingCoordinator.chooseOutsideGameCards`, `StaticChoiceWindowMaterializer`
- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), a choice per card category among revealed cards
  - Contract: unknown which outer prompt the choice carries and whether each
    category is its own request.
  - Leyline: asks one optional single pick per category (Relentless Pursuit,
    Green Sun's Twilight, Ojer Kaslem), each under the choose-a-card outer
    prompt, with every revealed card in `unfilteredIds` and that category's
    cards in `ids`
    ([SelectNReq.filtered-reveal](prompts/SelectNReq.md#SelectNReq.filtered-reveal)).
    A library-origin `ChooseFromDefined` choice covered by a public reveal in the same resolution
    (Sanar, Innovative First-Year) uses the same filtered selection rather
    than `SearchReq`. It shows the revealed cards still in the library; a card
    already moved by a previous pick is no longer shown or selectable.
  - Owner: `TargetingCoordinator.chooseCardsForEffectMultiple`, `TargetingCoordinator.chooseSingleEntity`, `CardSelectWindowMaterializer`
- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), a choice over the chooser's hand and the top of their library
  - Contract: unknown which outer prompt the choice carries.
  - Leyline: asks one `Resolution` choice under the choose-a-card outer prompt,
    with the hand and the top card in `ids` and `unfilteredIds` (Eladamri,
    Korvecdal). Only the chooser is sent the offered cards.
  - Owner: `ChooseCardsForEffectPlanner`, `CardSelectWindowMaterializer`
- **`compat`** — [SelectNReq.discard-unless-type-refused](prompts/SelectNReq.md#SelectNReq.discard-unless-type-refused) *(provisional statement)*
  - Contract: a refused selection is asked again.
  - Leyline: after five refused selections in a row, discards one card of the
    named type without asking, so an automatic answerer cannot hold the
    game. Cards of the named type are listed first.
  - Owner: `TargetingCoordinator.chooseCardsToDiscardUnlessType`
- **`diverges`** — [SelectNReq.search-zones](prompts/SelectNReq.md#SelectNReq.search-zones) *(provisional statement)*
  - Contract: a "may search" over several zones is one zone choice with
    `minSel` `0`.
  - Leyline: when the "may" belongs to a triggered ability (Fang-Druid
    Summoner, Agency Outfitter), the trigger's yes/no `OptionalActionMessage`
    comes first and the zone choice follows; when the search effect itself is
    not optional, as on Agency Outfitter, the zone choice has `minSel` `1`.
  - Owner: `PlayerController.confirmTrigger`, `StaticChoiceCoordinator.chooseSearchZones`
- **`compat`** — [Open points](prompts/SelectNReq.md#open-points), a search the player must make over several zones
  - Contract: unknown whether the zone choice requires a zone.
  - Leyline: asks the zone choice with `minSel` `1`, so at least one zone is
    searched (Say Its Name).
  - Owner: `StaticChoiceCoordinator.chooseSearchZones`
- **`diverges`** — [SelectNReq.mana-color](prompts/SelectNReq.md#SelectNReq.mana-color) *(provisional statement)*
  - Contract: a color choice made while a mana ability resolves uses
    `ManaFromAbility` with `Resolution`.
  - Leyline: every static choice uses `Resolution` for both contexts,
    including the color choice of a triggered mana ability such as Fertile
    Ground's additional mana. A mana-ability color choice over fewer than five
    colors is sent as `listType=StaticSubset` with `StaticList_CardColors` and
    the allowed ids, not `Static` with `StaticList_Colors`, so the client
    cannot pick a color Forge refuses. The Arena client presents and accepts
    that restricted list for a mana ability's color choice, such as Kinnan,
    Bonder Prodigy's added mana when Faeburrow Elder is tapped.
  - Owner: `StaticChoiceWindowMaterializer.buildRequest`,
    `StaticChoiceCoordinator.chooseColor`, `StaticChoiceCoordinator.chooseColors`

#### SelectNgroupReq

- **`absent`** — [SelectNgroupReq](prompts/SelectNgroupReq.md), the entity
  - Leyline: asks for a pile with a [named label choice](#named-label-choice)
    whose labels name the face-up cards and count the face-down ones.
  - Owner: `PlayerController`

#### SelectReplacementReq

- **`diverges`** — [Row identities](prompts/SelectReplacementReq.md#request)
  - Contract: `affectedObject` is the object whose event is replaced, an
    identity separate from `objectInstance`.
  - Leyline: sets `affectedObject` to the host of the replacement ability in
    every row, which is correct only when the replacement affects its own
    host.
  - Owner: `ReplacementWindowMaterializer`
- **`diverges`** — [Request](prompts/SelectReplacementReq.md#request)
  - Contract: competing replacement effects on one event are offered as
    `SelectReplacementReq` rows.
  - Leyline: offers only madness exiles that way. Optional replacements from
    distinct cards, such as several dredge cards on one draw, are one
    `SelectNReq` of their source cards where choosing none declines them
    all; other competing effects are a `SelectNReq` that asks which one
    applies next, repeated while more than one applies. Copies of one effect
    apply without a request. Redirections of the next N damage
    (`ReplaceSplitDamage`) that would do the same thing are offered once. Each
    names where the damage goes, and what it protects when that is the effect's
    own source; otherwise Forge's description stands in. Other redirections are
    listed under that description alone.
  - Owner: `PlayerController.chooseSingleReplacementEffect` asks for the choice.
    `OptionalReplacementRun` remembers the answer across Forge confirmations.

#### SelectTargetsReq

`PlayerController.withTargeting` keeps the current ability available to
Forge callbacks until the choice returns. For a spell copy targeting the stack,
the callback names the copy's host card ([SelectTargetsReq.copy-source](prompts/SelectTargetsReq.md#SelectTargetsReq.copy-source)).
`TargetingWindowCapture` can then stage the copy before Forge admits it,
so the request and submission name the same stack object.

When a copy changes targets, `chooseNewTargetsFor` holds the original division so a retained
target keeps its share without a second allocation prompt. When the carried
amounts left for the new targets differ, each new target but the last is asked
which amount it takes through a `SelectNReq` over the amounts, the choice
desktop Forge asks (CR 115.7f); no client shape for it is known.

`MatchTargetingInteractionRuntime` checks the connected seat, game state and
latest request ID when accepting a selection or submission. A stale
reply leaves the current choice outstanding. A `SubmitTargetsReq` with fewer
selected targets than the request's `minTargets` is answered with
`IllegalRequest` (`InvalidOptionSelection`) and the request stays open. Cancellation uses the choosing
seat and state without a response ID.

When an effect changes the target of a spell and Forge requires a new one (CR 115.7a), the request
carries `allowCancel=No` without `allowUndo` and a cancel is refused. Players, creatures and stack
objects that Forge's filter rules out, such as the old target, are not offered. No client shape
for this request is known; the cancellation policy is Forge's rule.

- **`diverges`** — [SelectTargetsReq.groups-together](prompts/SelectTargetsReq.md#SelectTargetsReq.groups-together)
  - Contract: a targeting ability with several target requirements presents
    every requirement's group in each request.
  - Leyline: publishes one requirement per targeting window, so each
    request carries a single group and the requirements are asked one after
    another, each with its own submission.
  - Owner: `TargetingWindowMaterializer`, `TargetingCoordinator`
- **`diverges`** — [SelectTargetsReq.trigger-echo](prompts/SelectTargetsReq.md#SelectTargetsReq.trigger-echo)
  - Contract: after a selection, the echoed request for a triggered ability
    carries `allowCancel=Abort` and `allowUndo=true`.
  - Leyline: fixes the cancellation policy per window, so every echo for a
    triggered ability keeps `allowCancel=No` without `allowUndo`.
  - Owner: `TargetingWindowMaterializer.rePrompt`, `TargetingWindowCapture`

#### Decisions answered for the player

Forge asks the player these decisions and Leyline answers them without a
prompt. Rows are sorted by the Forge cards whose scripts reach them. Answers
under an `AutomaticAnswerRule` (no choice is lost), a `PromptOptionGap`, a
prompt timeout or a non-interactive probe are not listed.

| Decision | Leyline answer | Cards reached | Prompt shape | Owner | Disposition |
|---|---|---|---|---|---|
| Order of several spells or copies put on the stack at once | Forge's order | storm, replicate and multi-copy effects, about 80 cards | `OrderReq` (grounded for triggers only) | `ClientGuiGame.order` | accepted: copies of one spell; order changes only which copy resolves first |
| Companion: which eligible companion, and whether to reveal it | the companion the deck names, revealed (none when that card is not eligible); for a deck that names none, the first eligible card, revealed, on either seat | 10 | none: the deck names its companion before the game, which reveals it ([Companion](mechanics/Companion.md)) | `chooseDesignatedCompanion` (`PlayerController`, `RevealTrackingAiController`) | accept the exact eligible match when named; retain the first-eligible fallback only when unnamed |
| Commander colour chosen before the game | the deck's most prominent offered colour | 3 (Faceless One, Prismatic Piper, Clara Oswald) | none: Forge asks only while it builds the command zone at match setup, before anything reaches the player | `PlayerController.chooseColor` | accepted rule on both heads: the Arena client carries none of these cards, and three cards do not justify changing when Forge asks (#1045) |

Announcements of a decision's result reach the player through no prompt
either: Forge announces the result of another player's choice or a random
result (`notifyOfValue`). The chosen pile (32 cards)
is published as object `ChoiceResult` rows from the chooser's controller,
human or AI. An announced chosen type (179), protection colour (162) or
colour (135) is published as a static-list `ChoiceResult` row
(`recordAnnouncedChoice`); a type with no list value, and protection from
anything but a colour, publish nothing. Forge announces only a few chosen
numbers, so a number chosen for a `ChooseNumber` effect is published as a
`number` row by the chooser's own controller, human or AI
(`recordChosenNumber`). A secretly chosen number, a guess at it, and an
amount to pay publish nothing: a number a later unless-cost of the same
effect pays (energy, life or mana; 28 scripts, such as Harnessed Lightning),
and any `ChooseAnyNumber` amount, including Volcano Hellion's amount of
damage, which is treated like one (unconfirmed). A number chosen at random is
published from its announcement as a row with no domain
(`recordAnnouncedChoice`). The Arena client draws no number row, chosen or
random (By Invitation Only with the AI choosing, Expel the Interlopers with
the player choosing, Haktos the Unscarred's random number): the rows are sent,
not seen drawn, and harmless; the card detail on hover is unchecked. Chosen players (122), generic
modes (154) and dungeon rooms correctly publish no row: the player gets none
for them, and a mode's picked object has its own. Coin flips publish no row
either: a coin flip carries its result on its own
[CoinFlip](annotations/CoinFlip.md) annotation, tested for a flip made by
an activated ability, by each player in turn, repeatedly until a loss, as a
card enters and as a cumulative upkeep cost (Krark's Thumb: see
[CoinFlip](#coinflip) below), and a die roll on [DieRoll](annotations/DieRoll.md). Leyline drops the rest:
votes (37) where no other annotation shows the result.

Accepted, not decisions Leyline makes for the player:

- Mana payment order and sources under automatic payment, cost part order
  and the pool mana spent: Forge's own human defaults; the player can pay
  manually.
- Sideboarding between games, Backup Plan starting hands and ante: formats
  Leyline does not run.
- `ClientGuiGame.assignCombatDamage`, `getInteger`, `manipulateCardList` and
  free-text `showInputDialog`: shadowed by `PlayerController` overrides in
  play; each logs when reached.

### Annotation exceptions

#### AbilityInstanceCreated

- **`diverges`** — [Lifecycle](annotations/AbilityInstanceCreated.md#lifecycle), instance IDs of mana abilities
  - Contract: a mana ability activation normally names a new instance ID.
  - Leyline: derives the mana ability instance from a surrogate keyed by the
    source card, so every activation of one land or creature names the same
    instance ID for the whole game. Within one spell's or ability's payment,
    every activation of one source is therefore published as a single
    bracket. The bracket has one `AbilityInstanceCreated`, a
    `TappedUntappedPermanent` when any of those activations taps the source,
    one `UserActionTaken` (`actionType` `4`) per distinct mana ability, one
    `ManaPaid` per mana, and one `AbilityInstanceDeleted`. A permanent
    tapped to pay for another source's activation retains its tap event
    when its own triggered ability contributes mana. The Contract
    expects one bracket per activation
    ([Activate_Mana.bracket](actions/Activate_Mana.md#Activate_Mana.bracket)).
    One activation that makes several mana, such as Sol Ring, matches it.
  - Owner: `FrameIdResolver.manaAbilityForgeId`, `TransferAnnotations`, `AnnotationPipeline`
- **`diverges`** — [Lifecycle](annotations/AbilityInstanceCreated.md#lifecycle), stack branch of a modal triggered ability not being ordered
  - Contract: `AbilityInstanceCreated` appears in the GSM that puts the
    ability on the stack.
  - Leyline: a modal triggered ability that is not ordered with other
    triggers is put on the stack by the GSM before its mode request, a modal
    `CastingTimeOptionsReq` or a label `SelectNReq`, without the row; the row
    comes in the GSM after the mode is chosen. If no mode is chosen, the
    ability is deleted and the row never comes. One the player orders is
    announced with its row in Pending, before its mode request, and gets no
    second row.
  - Owner: `StagedTriggers`

#### AbilityWordActive

- **`partial`** - [AbilityWordActive.permanent-count](annotations/AbilityWordActive.md#AbilityWordActive.permanent-count)
  - Leyline: intrinsic battlefield abilities with controller-turn life and
    descent counts, or counts of Halflings, legendary enchantments and
    colorless permanents. The first update after a control change uses the
    current controller without replacing the row. Stack and off-battlefield
    counts remain separate.
  - Owner: `AbilityWordValueRecognizers`

- **`diverges`** — [AbilityWordActive.update-in-place](annotations/AbilityWordActive.md#AbilityWordActive.update-in-place)
  - Contract: a change of `value` republishes the row under the same `id`.
  - Leyline: deletes the row and creates a new one when the value changes,
    for example for `Threshold` and `Delirium`. Permanent counts update in place.
  - Owner: `AbilityWordActiveKind`

#### AddAbility

For layered grants, `StateMapper` hides the grant row when the same
ability removal hides its slot on the recipient
([slot linkage](annotations/AddAbility.md#AddAbility.unique-ability-slot)).
Suppression changes the public row without ending the installed effect.

- **`absent`** — [Fields](annotations/AddAbility.md#fields), `grpid` of a granted keyword outside the common set
  - Contract: the grant uses the shared row of a card that prints the
    keyword.
  - Leyline: does so for deathtouch, double strike, first strike, flying,
    haste, hexproof, indestructible, lifelink, menace, protection, reach,
    trample and vigilance. A grant of shroud, defender, flash, fear,
    intimidate, wither, infect, prowess or skulk sends no `AddAbility` row.
    With the Forge catalog, such a grant from a static ability instead uses
    the row the catalog generates for the keyword.
  - Owner: `KeywordGrpIds`, `CardRepository.findGrantedKeywordAbilityGrpId`
- **`absent`** — [Fields](annotations/AddAbility.md#fields), an activated ability given by a resolving effect
  - Contract: the grant has a row, whatever kind of ability it gives.
  - Leyline: offers the ability but sends no row for it, as with Banishing Knack.
  - Owner: `AbilityRegistry.resolveActivated`
- **`absent`** — [Fields](annotations/AddAbility.md#fields), a granted ability that no catalog row names
  - Contract: `grpid` is the ability's definition.
  - Leyline: sends no row when neither the giving card's catalog entry nor the
    source card's printed rows name the ability. With the Forge catalog this
    covers the abilities of Class levels and scripts that Forge rewrites while
    granting, such as Bludgeon Brawl's.
  - Owner: `AbilityRegistry.grantedAbilityEntries`
- **`diverges`** — [Fields](annotations/AddAbility.md#fields), `affectorId` of an ability given by a copy's resolving ability
  - Contract: `affectorId` is the card whose effect gives the ability.
  - Leyline: names the card that was copied, as when a Clone of Dropkick
    Bomber gives its trigger. A copy's static ability names the copy.
  - Owner: `TraitGrant.giver`
- **`compat`** — [Variants](annotations/AddAbility.md#variants), packed and shared grants of abilities other than keywords
  - Contract: one row lists every ability and every recipient of an effect.
  - Leyline: sends one row and one effect identity for each ability and
    recipient.
  - Owner: `MechanicAnnotations`

#### BoonInfo

- **`absent`** — [BoonInfo](annotations/BoonInfo.md), the entity
  - Leyline: publishes no `BoonInfo` row and no `Boon` object, so a boon
    waiting for its event is not shown.

#### CardRevealed

- **`diverges`** — [CardRevealed.one-row-per-view](annotations/CardRevealed.md#CardRevealed.one-row-per-view)
  - Contract: one row per view, with `source_zone` fixed once the outcome is
    known.
  - Leyline: keys the row by its view and replaces it with a new row when
    `source_zone` changes, so a card revealed from the library and then put
    into the hand is named by a library-zone row and then a hand-zone row
    for the same view.
  - Owner: `CardRevealedKind`, `RevealStateContributor`
- **`compat`** — [Variants](annotations/CardRevealed.md#variants), lifecycle choice
  - Contract: most reveals use the unbracketed lifecycle; the selection rule
    is unknown.
  - Leyline: brackets every view with `RevealedCardCreated` and
    `RevealedCardDeleted`, and names only a resolving spell or ability as
    `affectorId`.
  - Owner: `RevealStateContributor`
- **`diverges`** — [CardRevealed.view-affected](annotations/CardRevealed.md#CardRevealed.view-affected)
  - Contract: a row names a view that is new in the row's GSM.
  - Leyline: the replacement row for a changed `source_zone` names the
    existing view.
  - Owner: `CardRevealedKind`

#### CastingTimeOption

- **`absent`** — [Variants](annotations/CastingTimeOption.md#variants), `Casualty`, `Bargain` and `OptionalCostPaid`
  - Contract: casualty, bargain and named optional costs produce rows of
    `type` `15`, `17` and `18`.
  - Leyline: builds rows only for `ChooseX`, `Kicker`, `AdditionalCost`,
    `ChooseOrCost` and `CastThroughAbility`.
  - Owner: `TransferAnnotations`
- **`absent`** — [Variants](annotations/CastingTimeOption.md#variants), ability rows and the transient Kicker row
  - Contract: an activated ability with a chosen X and the triggered ability
    of a kicked permanent carry a persistent row, and a kicked permanent's
    resolution can carry a transient Kicker row.
  - Leyline: builds rows only for spells, while they are on the stack.
  - Owner: `TransferAnnotations`

#### ChoiceResult

- **`diverges`** — [ChoiceResult.before-resolution](annotations/ChoiceResult.md#ChoiceResult.before-resolution) *(provisional statement)*
  - Contract: `ChoiceResult` precedes `ResolutionComplete` in its GSM.
  - Leyline: appends the prompt's choice results after the transfer and
    resolution annotations of the GSM, so a choice made while a spell or
    ability resolves follows its `ResolutionComplete`.
  - Owner: `AnnotationPipeline`
- **`absent`** — [Variants](annotations/ChoiceResult.md#variants), choices outside static-list and card-selection prompts
  - Contract: choices answered through other prompts, such as `PromptReq` or a
    declined optional choice with `Choice_Value` `-1`, also produce a row.
  - Leyline: records a choice result only from a static-list `SelectNReq`,
    from a card-selection `SelectNReq`, for a chosen pile (one row per
    card in it, `-1` for an empty pile), whoever chooses, for a card type,
    subtype, colour or protection colour chosen by another player or at random,
    and for a number chosen for a `ChooseNumber` effect, by a player or at
    random, except a secretly chosen number and a guess at it (The
    Toymaker's Trap), an amount of energy, life or mana to pay (Harnessed
    Lightning, Errant Minion) and any other `ChooseAnyNumber` amount (Volcano
    Hellion's damage, unconfirmed), which publish nothing. Chosen
    players, modes or actions picked as an effect resolves (only an object
    picked gets a row), dungeon rooms, and X costs correctly get no row.
    A shared card-type choice (Apex Observatory) does not use the `CardTypes`
    result path.
  - Owner: `MatchStaticChoiceInteractionRuntime`, `MatchCardSelectInteractionRuntime`,
    `recordChosenPile`, `recordAnnouncedChoice`, `recordChosenNumber`

#### CoinFlip

- **`diverges`** — [Lifecycle](annotations/CoinFlip.md#lifecycle), flips under Krark's Thumb
  - Contract: one `CoinFlip` row and one `PromptReq` per flip.
  - Leyline: under Krark's Thumb the player flips two coins and keeps one.
    Forge's `FlipCoinEffect.flipCoin` fires one flip event, for the kept
    coin, so only that coin gets a row and a prompt; the ignored coin gets
    none. Whether the ignored coin should get one is unconfirmed (see
    [Open points](annotations/CoinFlip.md#open-points)).
  - Owner: `GameEventCollector`
- **`compat`** — [Fields](annotations/CoinFlip.md#fields), a coin flipped by a spell
  - Leyline: `affectorId` is the resolving spell, and the row sits inside that
    spell's resolution.
  - Owner: `GameEventCollector`, `AnnotationPipeline`

#### CopiedObject

- **`partial`** — [CopiedObject](annotations/CopiedObject.md), an activated copy on a face-up nontoken permanent
  - Leyline: publishes the effective Forge copy layer with the permanent's original
    face and the copied definition, including a copied token. For a resolving ability
    the row keeps the source instance at activation, even if it left the battlefield.
    A copied Room keeps its parent as the copied definition while its doors open.
    The row retires with the layer.
  - Owner: `PermanentCopy`, `ObjectMapper`, `PermanentCopyEffects`
- **`partial`** — [entry replacement](annotations/CopiedObject.md#CopiedObject.entry-birth) and
  [resolving trigger](annotations/CopiedObject.md#CopiedObject.trigger-affector), a face-up nontoken permanent
  - Leyline: a permanent's own copy-as-enters replacement publishes a layer in
    its first Battlefield state, with a system affector and no ability definition.
    Entry modes that only modify the permanent itself do not add a copy layer.
    A resolving trigger uses the trigger's source permanent on the persistent
    row, including an already published source that left before resolution.
    `LayeredEffectCreated` names the resolving trigger's stack instance.
    The optional `Duration` encoding is unconfirmed and omitted. Spell-created
    effects, copy name exceptions and overlapping copy layers remain out of scope.
  - Owner: `PermanentCopy`, `ObjectMapper`, `PermanentCopyEffects`

#### Counter

- **`diverges`** — [Counter.keyword-grant](annotations/Counter.md#Counter.keyword-grant), a further keyword counter
  - Contract: not established for a keyword counter row whose count grows.
  - Leyline: Forge restarts the keyword effect on each added counter, so the
    `GameStateMessage` carries `LayeredEffectCreated` and
    `LayeredEffectDestroyed` for it; the row keeps its ID and slot.
  - Owner: `MechanicAnnotations`, `EffectTracker`
- **`compat`** — [Counter.keyword-grant](annotations/Counter.md#Counter.keyword-grant), a keyword the permanent can't have
  - Contract: unknown for a keyword counter whose keyword effect ends while
    the counter remains.
  - Leyline: sends the row again under the same ID as a plain `Counter` row,
    without `AddAbility`, `grpid` or `UniqueAbilityId`, so the client does
    not show a keyword the permanent lacks.
  - Owner: `MechanicAnnotations`, `PersistentAnnotationStore`

#### DamagedThisTurn

- **`diverges`** — [Lifecycle](annotations/DamagedThisTurn.md#lifecycle), retirement at the turn boundary
  - Contract: the row is normally deleted in the first GSM of the next turn.
  - Leyline: deletes the row when the upkeep step begins, so it survives the
    GSMs of the new turn's untap step.
  - Owner: `CombatAnnotations`, `PersistentAnnotationStore`
- **`diverges`** — [DamagedThisTurn.member-leaves](annotations/DamagedThisTurn.md#DamagedThisTurn.member-leaves) *(provisional statement)*
  - Contract: a member that receives a new instance ID is removed from the
    row in that GSM.
  - Leyline: leaves the row unchanged, so it keeps naming the old instance ID
    until the row is cleared. Such a row breaks the rule in the
    [annotation reference](annotations/README.md) that a row names objects by
    their current ID.
  - Owner: `PersistentAnnotationStore`

#### DelayedTriggerAffectees

- **`absent`** — [Variants](annotations/DelayedTriggerAffectees.md#variants), mana branch and holderless triggers
  - Contract: a delayed mana trigger carries `mana_to_add`, and a trigger
    that fires as it is created starts its row on the ability.
  - Leyline: builds rows only from pending trigger holders, and never writes
    `mana_to_add`.
  - Owner: `PersistentTemporaryFeedBuilder`

#### DieRoll

- **`compat`** — [Lifecycle](annotations/DieRoll.md#lifecycle), step 2
  - Leyline: the rows come straight after `ResolutionStart`, before the rows
    of anything the effect does ahead of the roll.
- **`compat`** — [Open points](annotations/DieRoll.md#open-points), ignored and modified dice
  - Leyline: an ignored die has its own row with `Ignored` `"TRUE"`, and a
    modifier changes only `Result`. A rerolled die has one row, with its new
    number.
  - Owner: `GameEventCollector`, `AnnotationPipeline`
- **`compat`** — [Fields](annotations/DieRoll.md#fields), a roll outside a resolution
  - Leyline: a roll paid as a cost or made by a mana ability names its card in
    `affectorId`, and a roll the rules ask for names nothing.
  - Owner: `GameEventCollector`, `AnnotationPipeline`

#### DungeonStatus

- **`compat`** — [DungeonStatus.current](annotations/DungeonStatus.md#DungeonStatus.current), a dungeon or room the card catalog has no row for
  - Leyline: writes `"nil"` for that key alone, so `CurrentRoom` can be
    `"nil"` while a dungeon is active.
  - Owner: `AnnotationBuilder.dungeonStatus`, `PersistentFeedBuilder`
- **`compat`** — [Open points](annotations/DungeonStatus.md#open-points), a second dungeon and two players with dungeons
  - Leyline: keeps completed dungeons in `AllDungeonsCompleted` beside the new
    current values, lists a dungeon completed twice once, and publishes one
    row per player that has dungeon state.
  - Owner: `DungeonSnapshot`, `AnnotationBuilder.dungeonStatus`

#### DynamicAbility

For granted flashback, `DynamicAbilities` names the live Forge keyword on
each graveyard recipient. On a split card, each half has its own generated
definition and Forge cost, and the `Cast` offer uses that half's `grpId`.
Overlapping temporary grants keep their original timestamps through Forge's
copy of each split face.
The generated definitions and `AddAbility` rows retire with the grant.
A selected cast retains its ID through targeting and payment.
Leyline offers printed and granted flashback separately when both apply
(`GrantedFlashbackTest`). The native client's presentation of both choices
is an open point.

- **`diverges`** — [DynamicAbility.offer](annotations/DynamicAbility.md#DynamicAbility.offer),
  given beam me up
  - Contract: each card's own generated ability is named in `abilityGrpId` and
    `alternativeGrpId`, and in the cast marker.
  - Leyline: `alternativeGrpId` and the marker's `alternateCostGrpId` name the
    granting card's ability, or `421` when it has no row for it. All cards it
    gives the keyword to share that ID, and the offer has no `abilityGrpId`.
  - Owner: `CastRails`, `ActionMapper`

#### EnteredZoneThisTurn

- **`diverges`** — [EnteredZoneThisTurn.one-row-per-zone](annotations/EnteredZoneThisTurn.md#EnteredZoneThisTurn.one-row-per-zone)
  - Contract: one live row per zone; an object entering a zone that already
    has a row is added to that row.
  - Leyline: adds a new single-object row for every transfer, so two objects
    entering the battlefield in one turn, or in one GSM, produce two rows with
    `affectorId` `28`.
  - Owner: `TransferAnnotations.annotationsForTransfer`, `EnteredZoneThisTurnKind`
- **`diverges`** — [Lifecycle](annotations/EnteredZoneThisTurn.md#lifecycle), retirement at the turn boundary
  - Contract: the rows of the ending turn are deleted when the next turn
    starts.
  - Leyline: deletes a row only in the upkeep of its object's controller's
    turn, including a shared team turn. A creature that enters during its controller's turn stays listed
    through the opponent's whole next turn.
  - Owner: `EnteredZoneThisTurnKind.shouldExpire`
- **`diverges`** — [EnteredZoneThisTurn.zone-affector](annotations/EnteredZoneThisTurn.md#EnteredZoneThisTurn.zone-affector)
  - Contract: every object in a row is in the zone named by `affectorId`.
  - Leyline: an object that passes through exile and returns in one GSM stays
    listed in the exile row under its intermediate ID, now in Limbo.
  - Owner: `TransferAnnotations.annotationsForTransfer`, `EnteredZoneThisTurnKind`

#### FaceDown

- **`absent`** — [FaceDown.disguise-on-stack](annotations/FaceDown.md#FaceDown.disguise-on-stack) *(provisional statement)*
  - Contract: a disguised spell carries its row on the stack, and the row
    stays live when the spell resolves onto the battlefield.
  - Leyline: creates the disguise row only once the face-down permanent is on
    the battlefield.
  - Owner: `PersistentFeedBuilder`
- **`compat`** — [Open points](annotations/FaceDown.md#open-points), morph
  - Contract: the morph path's `REASON` and `abilityGrpId` are unknown.
  - Leyline: publishes no row for a face-down permanent with morph or
    megamorph. Its `isFacedown` object and `SpecialTurnFaceUp` offer carry
    the state.
  - Owner: `PersistentFeedBuilder`
- **`compat`** — [Open points](annotations/FaceDown.md#open-points), manifest
  - Contract: the ordinary manifest path's `REASON` and `abilityGrpId` are
    unknown.
  - Leyline: publishes no row for a permanent manifested by an effect other
    than manifest dread. Its `isFacedown` object and `SpecialTurnFaceUp` offer
    carry the state.
  - Owner: `PersistentFeedBuilder`

#### GroupedIds

- **`absent`** — [GroupedIds](annotations/GroupedIds.md), the entity
  - Leyline: publishes no `GroupedIds` row, so the piles are not marked on the
    cards while one is chosen.

#### InstanceRevealedToOpponent

- **`diverges`** — [InstanceRevealedToOpponent.not-library](annotations/InstanceRevealedToOpponent.md#InstanceRevealedToOpponent.not-library) *(provisional statement)*
  - Contract: no row names a card in a library.
  - Leyline: records opponent knowledge for a card revealed from a library
    as well, until the card moves or the library is shuffled. When a card
    returns at a randomized library position, its earlier reveal is still
    public but does not mark the new library ID as known.
  - Owner: `OpponentKnowledgeTracker`, `RevealStateContributor`, `InstanceRevealedToOpponentKind`
- **`diverges`** — [InstanceRevealedToOpponent.retired-on-rename](annotations/InstanceRevealedToOpponent.md#InstanceRevealedToOpponent.retired-on-rename) *(provisional statement)*
  - Contract: the row is deleted in the GSM whose `ObjectIdChanged` renames
    its card.
  - Leyline: keeps some rows after the card is renamed, for example when it
    moves from the hand to the battlefield.
  - Owner: `InstanceRevealedToOpponentKind`

#### LayeredEffectCreated

- **`compat`** — [Open points](annotations/LayeredEffectCreated.md#open-points), retiring an identity for a static that never applied
  - Contract: whether such an identity ends with `LayeredEffectDestroyed` when
    its permanent leaves the Battlefield is not yet known.
  - Leyline: sends `LayeredEffectDestroyed` for it in the GSM where the static
    is no longer on the Battlefield.
  - Owner: `EffectTracker.diffBoosts`

#### LinkInfo

- **`partial`** — [Variants](annotations/LinkInfo.md#variants), `LinkType` `2` for sacrifice costs
  - Contract: an activated ability that sacrifices an object as a cost, such
    as a Clue's or a Food's, carries a row naming the sacrificed object.
  - Leyline: links a stack activation to its own sacrificed source and
    retains the activated discover link. Sacrificing a different permanent
    as a cost is still uncovered.
  - Owner: `AnnotationPipeline`
- **`absent`** — [Variants](annotations/LinkInfo.md#variants), `Parity` and `Amount` choices
  - Contract: parity and amount choices are remembered under `LinkType` `3`.
  - Leyline: remembers a chosen card type or subtype, a named card and the
    first chosen color, but not parity or amount.
  - Owner: `PersistentFeedBuilder`
- **`diverges`** — [LinkInfo.choice-with-result](annotations/LinkInfo.md#LinkInfo.choice-with-result) *(provisional statement)*
  - Contract: the row first appears with the choice's `ChoiceResult`.
  - Leyline: derives the row from the permanent's remembered choice. A
    shared card-type choice (Apex Observatory) can resolve to a remembered
    `CardType` even though its choice route cannot publish that result.
  - Owner: `PersistentFeedBuilder`, `MatchStaticChoiceInteractionRuntime`

#### LoopCount

- **`absent`** — [LoopCount](annotations/LoopCount.md), the entity
  - Leyline: publishes no `LoopCount` row. Forge repeats the process the right
    number of times.

#### LoyaltyActivationsRemaining

- **`compat`** — [Open points](annotations/LoyaltyActivationsRemaining.md#open-points), additional activations
  - Leyline publishes the largest positive allowance Forge reports for any loyalty ability on the planeswalker. A grant can apply to one ability. Shared uses count once. The row changes with the count and disappears when no uses remain. Timing and payment can still restrict the actions offered.
  - Owner: `SnapshotCapture.captureCard`, `LoyaltyActivationsRemainingKind`

#### MiscContinuousEffect

- **`partial`** - [MiscContinuousEffect.hand-size-layered](annotations/MiscContinuousEffect.md#MiscContinuousEffect.hand-size-layered)
  - Leyline: an active battlefield static granting unlimited hand size
    identifies its source and each affected seat. The player and row
    both carry 2147483647. The layer starts on application, including
    for a Room that unlocks later. Dormant layers are not preallocated.
  - For [MiscContinuousEffect.hand-size-finite](annotations/MiscContinuousEffect.md#MiscContinuousEffect.hand-size-finite),
    one fixed, applied battlefield modifier also gets a row with Forge's
    effective maximum. Overlapping or variable finite modifiers and nonbattlefield
    sources have no rows. Extra phases and extra turns have no rows yet.
  - Owner: `SnapshotCapture`, `HandLimitEffects`
- **`partial`** - [MiscContinuousEffect.land-qualification](annotations/MiscContinuousEffect.md#MiscContinuousEffect.land-qualification)
   - Leyline: publishes a temporary grant of one additional land play from
     a resolving spell or a battlefield trigger with a bound ability
     definition. It keeps the original source while the Forge effect lives,
     independent of the available actions. It does not cover permanent static
     grants, other amounts, or spells without a tracked stack-to-zone resolution.
   - Owner: `PersistentFeedFactsCapture`, `TimedQualificationProjection`

#### ModifiedCost

- **`partial`** - [ModifiedCost.combined-row](annotations/ModifiedCost.md#ModifiedCost.combined-row)
  - Leyline: each locked door has its own combined row and layer identity.
    Unlocking drops only that row, without a destroy event. Relocking
    introduces a fresh effect. The parent keeps its definition and shows
    the unlocked name, colors and abilities. This requires both linked face
    definitions. Companion objects are a separate projection.
  - Owner: `RoomState`, `EffectTracker`, `MechanicAnnotations`, `ObjectMapper`

#### ModifiedLife

- **`diverges`** — [ModifiedLife.affector](annotations/ModifiedLife.md#ModifiedLife.affector)
  - Contract: every row names what changed the life total.
  - Leyline uses the gain's source card from Forge. A combat gain uses the
    same battlefield instance as the hit. A matching ability uses its stack
    instance and a spell uses its stack identity before the move. Lifelink
    from any noncombat hit, including one by the creature's own ability,
    names the creature as its hit does, after the damage and inside the
    resolution. See
    [life gain checks](../protocol-conformance.md#life-gain).
  - When a prompt ends the frame before an ability finishes resolving, a
    gain before that prompt names the source card, not the ability instance.
  - For direct loss Leyline reads the resolving spell or ability when
    Forge changes life. Combined damage names the first life-changing
    source for each seat. The following life change supplies the amount
    after replacement effects. [Life loss checks](../protocol-conformance.md#life-loss)
    bind the source and reject missing affectors in validated streams.
  - A pay-life land without a catalog row has no replacement row to name;
    its payment names the entering land.
  - Life paid as a cost before a
    later cost part prompts names the paying permanent, not the ability: no
    ability object is sent before that prompt. The same activation names
    the ability when the life is paid after the instance exists, so the
    affector depends on payment timing; see
    [Open points](annotations/ModifiedLife.md#open-points).
  - Owner: `GameEventCollector`, `AnnotationPipeline`, `CombatAnnotations`, `InvariantChecker`
- **`diverges`** — [AnnotationOrdering.resolution-bracket](stream/annotation-ordering.md#AnnotationOrdering.resolution-bracket), `ModifiedLife` rows without an affector
  - Contract: an effect's rows sit between its `ResolutionStart` and
    `ResolutionComplete`.
  - Leyline: appends a `ModifiedLife` row that has no `affectorId` after the
    frame's other rows, outside the resolution that changed the life total.
  - Owner: `AnnotationPipeline`

#### ModifiedPower

- **`diverges`** — [ModifiedPower.persistent](annotations/ModifiedPower.md#ModifiedPower.persistent), [ModifiedPower.co-type](annotations/ModifiedPower.md#ModifiedPower.co-type)
  - Contract: `ModifiedPower` and `ModifiedToughness` appear only as
    persistent co-types of a `Counter` or `LayeredEffect` row.
  - Leyline: carries them that way for tracked boosts, temporary base stats set by
    `Animate` on permanents with exactly the Artifact and Creature card types,
    base stats set by an Aura with `AffectedDefined$ Enchanted`, `+1/+1` and
    `-1/-1` counters, and earthbend. Other sources, including `EnchantedBy`
    statics such as Cursed Role, characteristic-defining abilities, P/T switches
    and other counter types, can produce bare transient `ModifiedPower` and
    `ModifiedToughness` rows.
  - Owner: `MechanicAnnotations`, `AnnotationPipeline`, `SourcedContinuousEffects`

#### ModifiedType

- **`absent`** — [Variants](annotations/ModifiedType.md#variants), type effects outside the projected branches
  - Contract: every continuous effect that changes a type line publishes a
    row, including animated lands and artifacts, Spacecraft thresholds and
    perpetual and type-replacement effects.
  - Leyline: emits `ModifiedType` for temporary `Animate` with exactly Artifact
    and Creature as the resulting card types, static Aura card-type replacement without a basic land
    type, crew, reconfigure and earthbend. A single Forge type contribution that
    lasts until end of turn or depends on a tapped source includes each
    `temporaryCardType` value once and emits a subtype row when the
    contribution adds a subtype. Other `Animate` type lines, including
    animated lands and artifact enchantments, other temporary-card-type shapes,
    Spacecraft thresholds, perpetual, add-only Aura type changes, subtype-only
    Aura replacements (such as Noggle the Mind), and the co-typed basic-land
    replacement branch remain absent.
  - Owner: `VehicleAttachContributor`, `EarthbendEmitter`, `SourcedContinuousEffects`
- **`diverges`** — [Variants](annotations/ModifiedType.md#variants), reconfigure on the plain branch
  - Contract: an attached reconfigure Equipment's row is a plain row, with
    `effect_id` only.
  - Leyline: adds `sourceAbilityGRPID`, the attach ability, to that row, and
    ends it with `LayeredEffectDestroyed`.
  - Owner: `VehicleAttachContributor`

#### PermanentRegenerated

- **`absent`** — [PermanentRegenerated](annotations/PermanentRegenerated.md) and [RegeneratePending](annotations/RegeneratePending.md), the entities
  - Leyline: a regenerated permanent stays on the battlefield, tapped, but
    neither its shield nor the regeneration is announced.

#### PhasedIn

- **`compat`** — [Open points](annotations/PhasedIn.md#open-points), several permanents and a phase-in by a spell
  - Leyline: publishes one row per returning permanent, none with an
    `affectorId`, also when a spell or ability phases it in.
  - Owner: `AnnotationBuilder.phasedPermanent`, `AnnotationPipeline`

#### PhasedOut

- **`compat`** — [Open points](annotations/PhasedOut.md#open-points), several permanents and a phase-out with no source
  - Leyline: publishes one row per permanent. A permanent that phases out with
    no resolving spell or ability gets a row with no `affectorId`.
  - Owner: `AnnotationBuilder.phasedPermanent`, `AnnotationPipeline`

#### Qualification

- **`absent`** — [Variants](annotations/Qualification.md#variants), predicates other than combat restrictions, combat keywords and supported play permissions
  - Leyline: publishes `QualificationType` `30`, `31`, `32` and `40`, and
    `47` for Adventure and visible exiled cards covered by a spell-created
    play permission with a tracked stack-to-zone resolution and a unique
     catalog effect row. The supported shape excludes copied spells that
     cease to exist on resolution. It also publishes `66` for the supported
     [temporary land grant](#misccontinuouseffect).
   - Owner: `PersistentFeedBuilder`, `QualificationType`, `TimedQualificationProjection`
- **`absent`** — [Lifecycle](annotations/Qualification.md#lifecycle), expiry warning
  - Leyline: the grant row remains until Forge's permission ends and then
    retires. The row carries no `durationWarning` update.
   - Owner: `TimedQualificationProjection`
- **`diverges`** — [Qualification.source-left](annotations/Qualification.md#Qualification.source-left) *(provisional statement)*, a combat restriction that outlasts its source
  - Contract: a row whose effect outlasts its source keeps naming the
    source's old instance ID.
  - Leyline: the combat qualification scan resolves `affectorId` and
    `SourceParent` to the source's current instance ID, so when the source
    leaves while its restriction lasts (a "can't block this turn" effect from
    a creature that then dies), the row is deleted and re-created under the
    source's new ID. Read from the code; no case is under test.
  - Owner: `CombatQualificationFactsCapture`, `PersistentFeedBuilder`

#### ReplacementEffect

- **`absent`** — [Variants](annotations/ReplacementEffect.md#variants)
  - Contract: replacement events carry transient rows, and pending
    replacements carry persistent rows.
  - Leyline: emits `ReplacementEffect` only on the pay-life entry branch. No
    other replacement effect produces a row on either rail.
  - Owner: `BlockingInteractionMaterializer.etbPayLifeOptional`
- **`compat`** — [Open points](annotations/ReplacementEffect.md#open-points), other choices made before a permanent enters
  - Contract: unknown whether choices other than the pay-life entry choice are
    bracketed by a persistent row.
  - Leyline: publishes none of them with a `ReplacementEffect` row. An
    optional copy entry is an `OptionalActionMessage` sourced from the host
    card, a mode choice a `CastingTimeOptionsReq` and a card choice a
    `SelectNReq`.
  - Owner: `PlayerController.confirmReplacementEffect`, `BundleBuilder.prepareModalChoiceWindow`, `BundleBuilder.prepareCardSelectWindow`

#### RemoveAbility

- **`diverges`** — [AddAbility](annotations/AddAbility.md), a removal that grants a replacement ability
  - Contract: Imprisoned in the Moon uses one row co-typed `RemoveAbility`
    and `AddAbility`, with a list of removed ability definitions.
  - Leyline: removal and grant use the existing separate projection paths.
    The Aura's distinct type and color rows do not depend on either path.
  - Owner: `AnnotationPipeline`, `MechanicAnnotations`

- **`compat`** — [Open points](annotations/RemoveAbility.md#open-points), face-down permanent
  - Contract: unknown whether a face-down permanent that loses its abilities
    carries a row.
  - Leyline: publishes the value `all` for a face-down permanent that loses
    all abilities, and no row for one that loses named keywords, so the row
    never names the hidden card's printed abilities. Grants older than the
    removal leave the face-down object either way.
  - Owner: `SnapshotCapture`, `StateMapper`

#### ResolutionStart

- **`diverges`** — [ResolutionStart.grpid](annotations/ResolutionStart.md#ResolutionStart.grpid)
  - Contract: `grpid` equals the resolving object's `grpId` or an entry of its
    `uniqueAbilities`.
  - Leyline: writes `grpid` `0` for some resolving abilities whose object
    carries a nonzero `grpId`.
  - Owner: `AnnotationPipeline`, `StateProjectionCompiler`
- **`compat`** — [Open points](annotations/ResolutionStart.md#open-points), a resolving face-down object
  - Contract: which identity `grpid` carries for an object with an
    `overlayGrpId` is an open point.
  - Leyline: writes the `grpId` of the face-down object each viewer receives,
    so a viewer who cannot see the face gets the face-down identity.
  - Owner: `StateProjectionCompiler.viewerRevealAnnotations`

#### Scry

- **`diverges`** — [Fields](annotations/Scry.md#fields), `affectorId`
  - Contract: the row names the resolving object that scried.
  - Leyline: sends the row without `affectorId`.
  - Owner: `AnnotationBuilder.scry`, `MechanicAnnotations`
- **`diverges`** — [Fields](annotations/Scry.md#fields), a scry with no recorded arrangement
  - Contract: `affectedIds` lists the looked-at cards, and `topIds` and
    `bottomIds` say where each went.
  - Leyline: for a scry that no chooser arranged, such as an AI seat's, sends
    `affectedIds` with the seat and empty `topIds` and `bottomIds`.
  - Owner: `AnnotationBuilder.scry`, `GameEventCollector`

#### ShouldntPlay

- **`absent`** — [Variants](annotations/ShouldntPlay.md#variants), `EntersTapped`, `Legendary` and `ConsequentialConditionNotMet`
  - Contract: the client is warned about tapped lands, duplicate legendary
    permanents and abilities whose condition is not met.
  - Leyline: emits only `RedundantActivation`, once, in the GSM where a
    Vehicle becomes crewed.
  - Owner: `VehicleAttachContributor`

#### Shuffle

- **`diverges`** — [Shuffle.separate-gsm](annotations/Shuffle.md#Shuffle.separate-gsm)
  - Contract: a card's arrival in a library and the `Shuffle` that retires its
    arrival ID are consecutive GSMs.
  - Leyline: splits a resolution whose last zone move is the arrival into the
    arrival GSM, which lists each arrival where it entered the library's
    prior order, and the `Shuffle` GSM, which deletes the arrival IDs. It still
    sends both in one GSM when a card moves after the shuffle in the same
    resolution. That covers most instants and sorceries, which go to the
    graveyard after their effect (Mnemonic Nexus), and Chaos Warp revealing
    a permanent card. It also sends one GSM when the cut already has several
    frames. The client accepts that shape (see
    [Lifecycle](annotations/Shuffle.md#lifecycle)).
  - Owner: `LibraryArrivalShufflePlanner`, `StateMapper.applyShuffleIdentityPlans`

#### SyntheticEvent

- **`absent`** — [Variants](annotations/SyntheticEvent.md#variants), `type` `3`
  - Contract: an object-scoped cue exists as `type` `3`.
  - Leyline: implements `type` `1` and has a [separate preview extension](#archenemy-commander-preview).
  - Owner: `AnnotationBuilder.syntheticEvent`
- **`absent`** — [Meaning](annotations/SyntheticEvent.md#meaning), `type` `1` for a spell's or ability's effect
  - Contract: a resolving spell or ability can be the `type` `1` source of a
    life loss; which losses carry no cue is an [open point](annotations/SyntheticEvent.md#open-points).
  - Leyline: sends one for combat damage, for life paid as a cost and for life
    paid as a land enters, not for life lost to a resolving effect.
  - Owner: `AnnotationPipeline`

#### TappedUntappedPermanent

- **`compat`** — [Open points](annotations/TappedUntappedPermanent.md#open-points), a cost tap beside paid life
  - Contract: open. For a `{T}, Pay 3 life` activation such as Tavern
    Swindler, the protocol lists `TappedUntappedPermanent` before
    `SyntheticEvent` and `ModifiedLife`.
  - Leyline: lists the tap after `SyntheticEvent` and `ModifiedLife`.
  - Owner: `AnnotationPipeline`, `MechanicAnnotations`

#### TriggeringObject

- **`diverges`** — [TriggeringObject.born-with-instance](annotations/TriggeringObject.md#TriggeringObject.born-with-instance)
  - Contract: the row first appears in the GSM whose `AbilityInstanceCreated`
    names the ability.
  - Leyline: for a trigger that chooses targets as it goes on the stack,
    publishes `AbilityInstanceCreated` with the target selection and the
    row only when the trigger's cast event is drained, two GSMs later. A
    trigger the player is ordering is announced in Pending; its row first
    appears when the trigger reaches the stack.
  - Owner: `AnnotationPipeline`
- **`diverges`** — [Variants](annotations/TriggeringObject.md#variants), source-and-event-objects and renamed-source branches
  - Contract: a row can name several objects of the trigger event, and can
    carry `NEW_OBJECT_ID` for a source that changed instance ID.
  - Leyline: [ward](mechanics/Ward.md#Ward.triggering-object) names the
    targeting stack object and the protected permanent when Forge supplies
    the targeting ability and it is still on the stack. Other triggers name
    one object. A [same-frame death](annotations/TriggeringObject.md#TriggeringObject.same-frame-death)
    names the battlefield instance when the frame contains one matching
    move and its graveyard object. [Direct self-return](annotations/TriggeringObject.md#TriggeringObject.self-return)
    also carries `NEW_OBJECT_ID` for that graveyard object.
    Vanished tokens have no graveyard successor. Delayed returns and moves
    across frames remain outside this rule. A trigger on a sacrifice or
    destruction event, rather than on the move, still names the graveyard
    instance and zone.
  - Owner: `GameEventCollector`, `TriggeringObjectProjection`, `ZoneTransferDetector`, `AnnotationPipeline`, `AnnotationBuilder.triggeringObject`

#### ZoneTransfer

- **`diverges`** — [ZoneTransfer.resolve-affector](annotations/ZoneTransfer.md#ZoneTransfer.resolve-affector) *(provisional statement)*
  - Contract: for a spell resolving from the stack whose controller owns it,
    a `Resolve` transfer names that seat. Spells whose owner and controller
    differ are not covered.
  - Leyline: names the priority player of the published state, or seat `2`
    when no player has priority. An opponent's instant that resolves while the
    active player receives priority is attributed to the active player.
  - Owner: `TransferAnnotations.annotationsForTransfer`, `StateMapper`
- **`absent`** — [Variants](annotations/ZoneTransfer.md#variants), `SBA_ZeroLoyalty`
  - Contract: a planeswalker put into the graveyard for zero loyalty moves
    with its own state-based category.
  - Leyline: the move falls back to the Battlefield to Graveyard `Destroy` category.
  - Owner: `TransferCategory`, `TransferCategoryResolver`

### Mechanic exceptions

#### BattleCry

- **`diverges`** — [BattleCry.no-pt-mod](mechanics/BattleCry.md#BattleCry.no-pt-mod) *(provisional statement)*
  - Contract: the Battle Cry pump carries no `PowerToughnessModCreated` rows.
  - Leyline: emits one `PowerToughnessModCreated` per affected creature for
    every created boost effect with a nonzero power or toughness change. Read
    from `MechanicAnnotations`; `EffectAnnotationPipelineTest` pins the
    companion row for a generic boost, and no test covers Battle Cry itself.
  - Owner: `MechanicAnnotations`

#### Behold

- **`absent`** — [Behold.cast-option](mechanics/Behold.md#Behold.cast-option) *(provisional statement)*
  - Contract: a paid behold cost marks the spell with a `CastingTimeOption`
    row of `type` `18` and `costType` `behold`.
  - Leyline: has no behold-specific cost seam and emits no `OptionalCostPaid`
    row, so a paid behold cost leaves no cast-option row.
  - Owner: `AnnotationBuilder.castingTimeOption`

#### Cascade

For a multi-card [residue](mechanics/Cascade.md#Cascade.residue), Leyline
deliberately omits `ObjectIdChanged` pairs to keep the random bottom order
private. `GameEventCollector` checks the moving `ChangeZoneAll` ability for
`RandomOrder` and bottom placement. `ZoneMoveLedger` uses the same handling
as [Discover](#discover): each `Put` survives, with no link to its public
source card. A no-hit Cascade that returns all cards within one frame also
retires their old library IDs. Ordered moves and singleton returns keep their
handoffs.

- **`diverges`** — [Cascade.no-resolution-start](mechanics/Cascade.md#Cascade.no-resolution-start) *(provisional statement)*
  - Contract: the Cascade ability's resolution carries no `ResolutionStart`
    row for the ability.
  - Leyline: brackets the Cascade ability like every resolving ability, with a
    `ResolutionStart` naming the ability before the reveal transfers.
  - Owner: `AnnotationPipeline`

#### Casualty

- **`absent`** — [Casualty.cast-option](mechanics/Casualty.md#Casualty.cast-option) *(provisional statement)*
  - Contract: a spell whose casualty cost is paid carries a `CastingTimeOption`
    row with `type` `15` and `casualtyAbilityGrpId`.
  - Leyline: emits no casualty row; casualty is paid as a binary keyword cost
    without a casting-time-option annotation.
  - Owner: `AnnotationBuilder.castingTimeOption`

#### Companion

- **`diverges`** — [Companion.designations](mechanics/Companion.md#Companion.designations)
  - Contract: paired seat and card designations are present from the first GSM.
  - Leyline: the opening deal reveals the public Sideboard card without the
    paired annotations. The regular game-state feed emits the designation pair.
  - Owner: `GsmBuilder.buildDealHand`, `PersistentFeedBuilder`

#### Delve

- **`diverges`** — [Payment lifecycle](mechanics/Delve.md#payment-lifecycle)
  - Contract: the full mana cost is asked first; the card selection follows
    for the generic mana still owed, with prompt `23`, `minSel` `1` and the
    delve ability in `CardId`.
  - Leyline: asks for the cards first, with prompt `23`, no `minSel` and
    the spell in `CardId`; choosing none is allowed and pays with mana alone.
    The rest is then paid automatically.
  - Owner: `CostPaymentCoordinator.chooseCardsToDelve`, `OneShotPayCostsMaterializer`
- **`absent`** — [Payment lifecycle](mechanics/Delve.md#payment-lifecycle), the delve ability
  - Contract: the payment creates an ability instance with ability `315`,
    deletes it in the GSM that exiles the cards, and records it with
    `UserActionTaken` `actionType` `12` before the spell's own row.
  - Leyline: writes only the `ManaPaid` rows with `substitution_grpid` `67`
    and the spell's `UserActionTaken`.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`

#### Discover

Leyline keeps the random order of a multi-card [residue](mechanics/Discover.md#Discover.residue)
private (CR 401.2, CR 701.57a). This is a local projection choice. `ZoneMoveLedger`
identifies the random return by Forge ability and destination. `ZoneTransferDetector`
retires the exile IDs in sorted order. When the cards leave and return within
one frame with no published exile IDs, it retires their pre-return library IDs
instead. `TransferAnnotations` emits each `Put`
without pairing a source with a library position, and `LinkedFaceCompanionProjector`
requires a visible library parent. The rest of the library keeps its IDs.
A singleton return keeps the ordinary identity handoff.

- **`diverges`** — [Declined lifecycle](mechanics/Discover.md#declined-lifecycle)
  - Contract: a declined card moves Exile to Hand with `category` `Put`.
  - Leyline: tags that transfer `Return`.
  - Owner: `TransferCategoryResolver`
- **`diverges`** — [Discover.cast-record-order](mechanics/Discover.md#Discover.cast-record-order)
  - Contract: the cast's `UserActionTaken` precedes the residue transfers and
    the ability's `ResolutionComplete`.
  - Leyline: sends it in that GSM after `ResolutionComplete` and
    `AbilityInstanceDeleted`.
  - Owner: `TransferAnnotations`

#### Disguise

- **`absent`** — [Disguise.turn-up](mechanics/Disguise.md#Disguise.turn-up) *(provisional statement)*
  - Contract: the GSM that turns a disguised permanent face up carries
    `TurnPermanent` before `UserActionTaken` with `actionType` `8`.
  - Leyline: flips the permanent and deletes its `FaceDown` row but emits
    neither `TurnPermanent` nor the accepted `UserActionTaken`, as recorded
    under `Special_TurnFaceUp`.
  - Owner: `ActionMapper.addSpecialTurnFaceUpActions`
- **`compat`** — [Disguise.envelope](mechanics/Disguise.md#Disguise.envelope), face-down permanent that loses its abilities
  - Contract: a face-down disguised object carries exactly one
    `uniqueAbilities` entry, `141939`; the branch where the permanent has lost
    its abilities is not known.
  - Leyline: omits the Ward {2} (`141939`) entry, as for a cloaked
    permanent, while an all-abilities, all-nonmana or Ward removal applies.
    Grants the removal does not hide still appear: grants newer than an
    all-abilities removal, and grants of other keywords under a Ward-only
    removal. It publishes `RemoveAbility` `all` for an
    all-abilities removal and no row for a keyword removal, as recorded under
    `RemoveAbility`.
  - Owner: `ObjectMapper.buildFaceDownObject`

#### Disturb

- **`diverges`** — [Disturb.accepted](mechanics/Disturb.md#Disturb.accepted)
  - Contract: `UserActionTaken` names the disturb ability in `abilityGrpId` and
    `alternativeGrpId`.
  - Leyline: finds no disturb ability for the cast face, so it sends
    `abilityGrpId` `0` and no `alternativeGrpId`. With the ability found,
    `abilityGrpId` would still be `0`, as recorded under `Escape`.
  - Owner: `GameEventCollector`, `TransferAnnotations.castSpellEventAnnotations`
- **`absent`** — [Disturb.cast-option](mechanics/Disturb.md#Disturb.cast-option)
  - Contract: the cast GSM creates a persistent `CastingTimeOption` row with
    the disturb ability.
  - Leyline: creates no row for a disturb cast.
  - Owner: `GameEventCollector`

#### DoubleTeam

- **`diverges`** — [Rules grounding](mechanics/DoubleTeam.md#rules-grounding), the lost keyword
  - Contract: the creature and its duplicate lose double team in every zone.
  - Leyline: with Arena card data both objects still list `253`, so the client
    shows the keyword on both. Forge makes no second duplicate (#1733).
  - Owner: `AbilityRemoval`, `SnapshotCapture`

#### Emerge

- **`diverges`** — [Emerge.sacrifice-choice](mechanics/Emerge.md#Emerge.sacrifice-choice) *(provisional statement)*
  - Contract: the permanent to sacrifice is chosen through a required
    `Selection` row of `CastingTimeOptionsReq` before mana is paid.
  - Leyline: asks with a `PayCostsReq` sacrifice selection, prompt `1029`.
  - Owner: `TargetingCoordinator.choosePermanentsToSacrifice`, `OneShotPayCostsMaterializer`

#### EmpowerJace

- **`diverges`** — [EmpowerJace.empty-loyalty](mechanics/EmpowerJace.md#EmpowerJace.empty-loyalty),
  [EmpowerJace.counters-next-gsm](mechanics/EmpowerJace.md#EmpowerJace.counters-next-gsm)
  - Contract: the token is created with empty `loyalty`, and its loyalty
    counters arrive in the next GSM.
  - Leyline: publishes the token, its `TokenCreated` row, its `CounterAdded`
    row and its final `loyalty` in one GSM.
  - Owner: `StateMapper`
- **`diverges`** — [EmpowerJace.counter-affector](mechanics/EmpowerJace.md#EmpowerJace.counter-affector)
  - Contract: `CounterAdded` names the resolving spell or ability.
  - Leyline: publishes `CounterAdded` for the empowered loyalty with no
    `affectorId`.
  - Owner: `MechanicAnnotations`
- **`diverges`** — [EmpowerJace.counters-before-complete](mechanics/EmpowerJace.md#EmpowerJace.counters-before-complete)
  - Contract: `CounterAdded` precedes `ResolutionComplete`.
  - Leyline: places `CounterAdded` after `ResolutionComplete`, and after
    `AbilityInstanceDeleted` when an ability empowers.
  - Owner: `AnnotationPipeline`
- **`compat`** — [Open points](mechanics/EmpowerJace.md#open-points), the choice among two or more Jace tokens
  - Contract: the client's prompt for this choice is unknown.
  - Leyline: asks a `SelectNReq` with `Resolution` contexts, `idType`
    `InstanceId` and the Jace tokens' instance IDs as `ids`; the response
    selects the token that gets the counters.
  - Owner: `ClientGuiGame.chooseSingleEntityForEffect`

#### Escape

- **`diverges`** — [Escape.accepted](mechanics/Escape.md#Escape.accepted) *(provisional statement)*
  - Contract: an accepted escape cast is recorded with the escape ability in
    both `alternativeGrpId` and `abilityGrpId`.
  - Leyline: writes `abilityGrpId` `0` whenever the cast ability equals the
    alternative cost, so the accepted row names the escape ability only in
    `alternativeGrpId`.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`

#### Exploit

- **`diverges`** — [Exploit.sacrifice-prompt](mechanics/Exploit.md#Exploit.sacrifice-prompt) *(provisional statement)*
  - Contract: the exploit sacrifice choice is a `SelectNReq` with prompt
    `5014` and `allowCancel` `Continue`.
  - Leyline: sends the sacrifice as a `SelectNReq` with prompt `180` and
    `allowCancel` `No`, the shape it uses for every sacrifice effect.
  - Owner: `CardSelectWindowMaterializer`, `SelectNEnvelope`
  - Pinned by: `MatchCardSelectInteractionRuntimeTest`

#### Foretell

- **`absent`** — [Foretell.special-cost](mechanics/Foretell.md#Foretell.special-cost) *(provisional statement)*
  - Contract: foretelling is offered as a `Special` action keyed by the card's
    foretell ability.
  - Leyline: offers foretelling as a `Cast` with that ability in
    `alternativeGrpId` and `abilityGrpId` `0`, as recorded for
    [Special.foretell-plot](actions/Special.md#Special.foretell-plot), so no
    foretell `Special` offer exists.
  - Owner: `ActionMapper`, `CastRails`
  - Pinned by: `ForetellActionTest`

#### Harmonize

- **`absent`** — [Harmonize.creature-choice](mechanics/Harmonize.md#Harmonize.creature-choice) *(provisional statement)*
  - Contract: the creature to tap is chosen through a `Selection` row of a
    `CastingTimeOptionsReq`.
  - Leyline: never builds a `CastingTimeOptionsReq` `Selection` row, so the
    harmonize creature is not offered through it.
  - Owner: `CastingTimeOptionsBuilder`
- **`absent`** — [Harmonize.offer](mechanics/Harmonize.md#Harmonize.offer) *(provisional statement)*
  - Contract: the graveyard offer carries the harmonize ability in both
    `abilityGrpId` and `alternativeGrpId`.
  - Leyline: sets only `alternativeGrpId` on the harmonize offer.
  - Owner: `CastRails`
- **`diverges`** — [Harmonize.accepted](mechanics/Harmonize.md#Harmonize.accepted) *(provisional statement)*
  - Contract: the accepted cast names the harmonize ability in both
    `alternativeGrpId` and `abilityGrpId`.
  - Leyline: writes `abilityGrpId` `0` whenever the cast ability equals the
    alternative cost.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`

#### JumpStart

- **`diverges`** — [JumpStart.offer](mechanics/JumpStart.md#JumpStart.offer) *(provisional statement)*
  - Contract: the graveyard offer carries `abilityGrpId` `170` and no
    `alternativeGrpId`.
  - Leyline: offers jump-start on its alternative-cost rail, with the
    jump-start ability in `alternativeGrpId`.
  - Owner: `CastRails`
  - Pinned by: `JumpStartLifecycleTest`
- **`diverges`** — [JumpStart.accepted](mechanics/JumpStart.md#JumpStart.accepted) *(provisional statement)*
  - Contract: the accepted cast carries `abilityGrpId` `170` and no
    `alternativeGrpId`.
  - Leyline: names the jump-start ability in `alternativeGrpId` and writes
    `abilityGrpId` `0`.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`

- **`diverges`** — [Cast lifecycle](mechanics/JumpStart.md#cast-lifecycle), discard as a cost
  - Contract: the discard is asked as an object-selection `PayCostsReq` with
    prompt `1024`, `minSel` and `maxSel` `1` and `allowCancel` `Abort`.
  - Leyline: asks every discard cost with a `SelectNReq`, outer prompt `1243`
    and inner prompt `1024`, no `minSel` and no `allowCancel`; choosing no
    card takes the cast back.
  - Owner: `CardSelectWindowMaterializer`, `SelectNEnvelope.default`

#### Madness

- **`diverges`** — [Madness.discard-to-exile](mechanics/Madness.md#Madness.discard-to-exile)
  - Contract: the discard moves the card Hand to Exile with `category`
    `Discard`.
  - Leyline: tags that transfer `CastSpell` when the card's spell-cast event
    is matched before its discard event.
  - Owner: `TransferCategoryResolver.categoryFromEvents`
- **`diverges`** — [Madness.decline](mechanics/Madness.md#Madness.decline) *(provisional statement)*
  - Contract: when a declined madness card goes to the graveyard, it moves
    there with `category` `Put`.
  - Leyline: tags that transfer `Resolve`, from the madness ability's
    resolution event.
  - Owner: `TransferCategoryResolver.categoryFromEvents`
- **`diverges`** — [Madness.accepted](mechanics/Madness.md#Madness.accepted) *(provisional statement)*
  - Contract: the accepted cast names the madness ability in both
    `alternativeGrpId` and `abilityGrpId`.
  - Leyline: writes `abilityGrpId` `0` whenever the cast ability equals the
    alternative cost.
  - Owner: `TransferAnnotations.castSpellEventAnnotations`

#### ManifestDread

- **`absent`** — [ManifestDread.manifest-transfer](mechanics/ManifestDread.md#ManifestDread.manifest-transfer) *(provisional statement)*
  - Contract: the manifested card moves Library to Battlefield with
    `category` `ManifestLike`.
  - Leyline: has no `ManifestLike` transfer category, so the move carries
    another category.
  - Owner: `TransferCategoryResolver`

#### Mutate

- **`diverges`** — [Mutate.order-prompt](mechanics/Mutate.md#Mutate.order-prompt)
  - Contract: the top-or-under choice is an `OptionalActionMessage` with prompt
    `143` and the mutate hint.
  - Leyline: asks with a [SelectNReq](prompts/SelectNReq.md) over the two
    cards for the one that goes on top.
  - Owner: `TargetingCoordinator`, `CardSelectWindowMaterializer`
- **`diverges`** — [Mutate.cast-marker](mechanics/Mutate.md#Mutate.cast-marker) *(provisional statement)*
  - Contract: the mutate `CastingTimeOption` row carries no
    `castAbilityGrpId`.
  - Leyline: defaults `castAbilityGrpId` to the alternative cost, so the row
    carries the mutate ability in both fields.
  - Owner: `ZoneTransferDetector`

#### Ninjutsu

- **`absent`** — [Ninjutsu.source-revealed](mechanics/Ninjutsu.md#Ninjutsu.source-revealed)
  - Contract: the GSM that commits the return cost creates a `RevealedCard`
    and an `InstanceRevealedToOpponent` row for the ninjutsu card, and the
    resolution deletes both.
  - Leyline: publishes reveal rows only for Forge reveal events, and the Forge
    ninjutsu ability has no reveal step, so the ninjutsu card stays hidden in
    the hand while the ability is on the stack.
  - Owner: `RevealStateContributor`

#### OpeningHand

- **`diverges`** — [OpeningHand.no-resolution-complete](mechanics/OpeningHand.md#OpeningHand.no-resolution-complete)
  - Contract: the opening-hand put GSM carries `ResolutionStart` but no
    `ResolutionComplete` for the opening-hand ability.
  - Leyline: emits `ResolutionComplete` between the transfer and
    `AbilityInstanceDeleted`.
  - Pinned by: `OpeningHandLifecycleTest`, whose expected lifecycle order
    includes the `ResolutionComplete`; update it with the fix.
  - Owner: `TransferAnnotations`
- **`diverges`** — [OpeningHand.accepted](mechanics/OpeningHand.md#OpeningHand.accepted),
  an opening-hand ability that keeps the card in hand
  - Contract: every opening-hand action is recorded by `UserActionTaken`
    `actionType` `15` naming the opening-hand ability.
  - Leyline: an accepted reveal records no `UserActionTaken` and no ability
    lifecycle; the reveal shows only through Forge's reveal effect.
  - Owner: `OpeningHandActionCoordinator`, `GameEventCollector`

#### Overload

- **`diverges`** — [Overload.option](mechanics/Overload.md#Overload.option)
  - Contract: the overload `CastingTimeOption` carries `type` `13` and
    `alternateCostGrpId`, without `castAbilityGrpId`.
  - Leyline: also sets `castAbilityGrpId` on the row.
  - Owner: `GameEventCollector`

#### Paradigm

- **`diverges`** — [Paradigm.self-exile](mechanics/Paradigm.md#Paradigm.self-exile)
  - Contract: a resolving Paradigm spell moves Stack to Exile with `category`
    `Exile` after its `ResolutionComplete` in the same GSM.
  - Leyline: moves it with `category` `Exile` but publishes no
    `ResolutionStart` or `ResolutionComplete` for the spell, because those
    rows follow the `Resolve` category.
  - Owner: `TransferAnnotations.annotationsForTransfer`, `ZoneTransferDetector`

#### Prowess

- **`diverges`** — [Prowess.no-resolution-start](mechanics/Prowess.md#Prowess.no-resolution-start)
  - Contract: the resolution GSM of a prowess trigger carries
    `ResolutionComplete` and no `ResolutionStart` for it.
  - Leyline: emits `ResolutionStart` before `ResolutionComplete` for every
    resolving triggered ability, prowess included.
  - Owner: `AnnotationPipeline`

#### Sneak

- **`diverges`** — [Sneak.option](mechanics/Sneak.md#Sneak.option)
  - Contract: a spell cast for its sneak cost carries `CastingTimeOption`
    `type` `13` with `alternateCostGrpId` the sneak cost ability and no
    `castAbilityGrpId`.
  - Leyline: also writes `castAbilityGrpId` equal to the sneak cost ability.
  - Pinned by: `SneakLifecycleTest`, which asserts the extra
    `castAbilityGrpId` key; update it with the fix.
  - Owner: `GameEventCollector`

#### Specialize

- **`diverges`** — [Specialize.request](mechanics/Specialize.md#Specialize.request) *(provisional statement)*
  - Contract: the color is chosen in a `CastingTimeOptionsReq` with one
    `CastingTimeOptionType_Specialize` row.
  - Leyline: asks for the color with a plain `SelectNReq` over
    `StaticList_Colors` before the ability goes on the stack, so the request
    does not name the five versions either
    ([Specialize.versions](mechanics/Specialize.md#Specialize.versions)).
  - Owner: `CostDecision`, `StaticChoiceWindowMaterializer`
- **`diverges`** — [Specialize.payable-colors](mechanics/Specialize.md#Specialize.payable-colors) *(provisional statement)*
  - Contract: only colors the player has a card to discard for are offered.
  - Leyline: offers all five colors; choosing one without a card to discard
    takes the activation back (#1129).
  - Owner: `CostDecision`

#### Spectacle

- **`absent`** — [Spectacle.condition-row](mechanics/Spectacle.md#Spectacle.condition-row)
  - Contract: a spectacle card in hand carries a `Spectacle`
    `AbilityWordActive` row while an opponent has lost life this turn.
  - Leyline: does not produce the row.
  - Owner: `PersistentAbilityWordFeedBuilder`
- **`diverges`** — [Spectacle.option](mechanics/Spectacle.md#Spectacle.option)
  - Contract: the spectacle `CastingTimeOption` carries `type` `13` and
    `alternateCostGrpId`, without `castAbilityGrpId`.
  - Leyline: also sets `castAbilityGrpId` on the row.
  - Owner: `GameEventCollector`

#### Station

- **`absent`** — [Station.threshold-on-entry](mechanics/Station.md#Station.threshold-on-entry)
  - Contract: the GSM in which a station card resolves onto the Battlefield
    creates one `StationLevelThreshold` row per striation, with `value` `0`.
  - Leyline: publishes the rows only once the permanent has a charge counter,
    so a station permanent that has never been stationed carries none.
  - Owner: `AbilityWordScanner`

#### Teamwork

- **`diverges`** — [Teamwork.payment-card-id](mechanics/Teamwork.md#Teamwork.payment-card-id)
  - Contract: the creature-payment `PayCostsReq` names, as `CardId`, the same
    spell instance ID that the teamwork `CastingTimeOptionsReq` row names.
  - Leyline: names a different stack instance ID from the one the option row
    named.
  - Pinned by: `TeamworkLifecycleTest`, which asserts that the payment
    `CardId` differs from the option row's spell; update it with the fix.
  - Owner: `DeferredCastCostPlanMaterializer`

#### Training

- **`diverges`** — [Training.condition-before-commit](mechanics/Training.md#Training.condition-before-commit)
  - Contract: the `Training` `AbilityWordActive` row is shown while
    attackers are being chosen and is deleted in the GSM that commits the
    attack.
  - Leyline: creates the row only from the committed attack, so it appears in
    the commit GSM and never during attacker selection.
  - Owner: `PersistentAbilityWordFeedBuilder`

#### Unearth

- **`absent`** — [Unearth.designation](mechanics/Unearth.md#Unearth.designation)
  - Contract: the resolution GSM creates a persistent `Designation` with
    `DesignationType` `26` on the returned permanent, with `source_grpid`
    naming the card.
  - Leyline: publishes no designation of type `26` for any card.
  - Owner: `CardStateDesignations`

#### Ward

- **`diverges`** — [Ward.tax-object](mechanics/Ward.md#Ward.tax-object)
  - Contract: the tax request's `manaCost` entries name the targeting spell
    or ability in `objectId`.
  - Leyline: names the permanent with ward, the source of the resolving ward
    ability.
  - Owner: `ManaSourcePaymentMaterializer`

## Leyline-defined shapes

Shapes Leyline emits that no protocol page defines. They are normative for
Leyline's heads only. A reviewer checks a change against the description here,
not against a protocol page.

### Printing IDs in embedded games

The host chooses the printing catalog for the match. The same set code and
collector number must map to the same slot for every viewer and for replay.
Keep collector numbers as strings, including leading zeros and suffixes.
Persist those references with the deck. Treat numeric IDs as catalog-local.

With a Forge catalog, call `ForgeCardRepository.registerPrinting` for the
selected rows before play. Each zero-based slot reserves 16 IDs starting at
`250000000 + 16 * index`. The parent uses the first ID and the linked faces
follow in catalog order. These rows share the definition's abilities.
The host versions the slot mapping alongside the definition catalog and
uses it to resolve artwork. Registration leaves name search unchanged.
Native games use the IDs in the installed card catalog directly.

Submit the parent IDs through `DeckSource.Cards`. A name-only list keeps
the default definition. Once Forge prepares the starting zones, the bridge
binds each submitted printing to a game-local card ID. The normal viewer
projection publishes the visible face through [Card.printing](object_types/Card.md#Card.printing).
No viewer needs a mapping of another player's deck or a stable handle to a
hidden card. A new card with the same name has no such binding.

### Commander tables of three and four

A person occupies seat 1, unless [only the AI plays](#tables-that-only-the-ai-plays). Each other seat is a person or Forge's AI. The opening snapshot deals a hand to each seat, and each person answers their own mulligan request. With one person the first active player comes from Forge when play begins; with several it is the [die-roll winner](#embedded-games-between-people).

| Seat | Revealed zone | Hand | Library | Graveyard | Sideboard |
|---|---:|---:|---:|---:|---:|
| 1 | 18 | 31 | 32 | 33 | 34 |
| 2 | 19 | 35 | 36 | 37 | 38 |
| 3 | 20 | 39 | 40 | 41 | 42 |
| 4 | 21 | 43 | 44 | 45 | 46 |

Command (26), stack (27), battlefield (28) and exile (29) are shared. Objects retain their own owner and controller. By default the player, its one-player team and its inactivity timer use the seat ID. An eliminated player's player and team rows become `Removed`; surviving seats retain their IDs. With three or four seats and several people, a person who concedes is eliminated like one who lost, and the others play on. An eliminated person keeps receiving the game. The session ends when the game has a winner, when its last person is out, or when any person concedes in a game of two seats or with only one person. Every person then receives the same `IntermissionReq.result`. When the last person goes out while two or more AI seats could play on, it is `WinLoss` with `winningTeamId = 0`, and `reason` `Concede` if that person conceded. A concession in a game of two seats names the opponent as the winner. A concession by the only person names the one surviving seat, or 0 when more than one survives.

The defender on each attack is its chosen player or permanent. Blocker offers follow Forge's defending-player and per-creature restrictions. In an ordinary trample division the overflow slot names the defending player's seat. The as-though-unblocked choice can instead name the attacked permanent. See [DeclareBlockersReq](prompts/DeclareBlockersReq.md) and [AssignDamageReq](prompts/AssignDamageReq.md).

#### Two-Headed Giant Commander preview

The explicit `commander-2hg` variant takes four Commander decks. Seats 1 and 2 form team 1, seats 3 and 4 form team 2. The room roster and the game state use those same team IDs. Each seat keeps its controller, prompts, timer, hand and battlefield objects. Forge runs shared turns and supplies the shared life total (initially 60), repeated on both player rows. Both partners can take main-phase actions and use their active-player clocks on their team’s turn. A partner may see the other hand, including Adventure and Omen companions. Its staged hand rows retain both viewers. Libraries and sideboards retain their ordinary visibility. Priority requests still address only the player making a decision. A concession loses the match for that team. The result names the winning team ID.

#### Archenemy Commander preview

The `commander-archenemy` variant takes four Commander decks. Seats 1–3 are
heroes on team 1 and seat 4 is an AI boss on team 2. Forge starts with the
boss and runs one shared turn for the heroes. Both teams start at 60 life.
Heroes see allied hands. The variant is `Archenemy` on the wire. A
concession awards the game to the opposing team. If another hero has a
pending decision, it completes before the concession takes effect.

Only the boss has a scheme deck. A scheme in motion is a public `Card`
with `CardType.Scheme` in Command. Its triggered ability uses the standard
stack `Ability` shape and names the scheme's catalog ID. The face-down
scheme deck has no zone or card objects in the projection.

Each scheme set in motion emits a transient `SyntheticEvent` with Int32
`type` 1000 and Int32 `grp_id` identifying the scheme. Its `affectorId` and
only `affectedIds` entry are the boss seat. This cue also covers schemes
that return to their deck before the next projected board.

#### Tables that only the AI plays

With `RuntimeMatchConfig.people` empty, Forge's AI plays seat 1 too, and the one connection watches from it with that seat's private cards. The initial state comes before the deal. No mulligan, starting-player or action request is sent. The game goes on after seat 1 is eliminated and ends with Forge's own result.

### Forge-text choice labels

A host can choose how cost and type choices are labelled for the whole
match. The default, `Native`, uses the client's prompt IDs and enum lists.
`ForgeText`, used by the Web head, adds a `Cost` prompt parameter of type
`NonLocalizedString` carrying Forge's description of the cost:

- on each optional-cost row of a `CastingTimeOptionsReq`, such as kicker or
  offspring, as the row's own `prompt`;
- on a `ChooseOrCost` branch choice, as one `Cost` parameter per branch on
  the inner `SelectNReq` prompt, aligned with its one-based `ids`, in place
  of the `PromptId` parameters `Native` sends.

The text is a label. It is not a recomputed total cost, and the row identity,
`ctoId` and response handling are the same in both modes.

For exactly one supported optional effect and its existing `Done` row,
`ForgeText` can also put a `CastEffectV1` non-localized parameter on each
row. Its decimal `sourceInstanceId:damage:scry` fields describe that row's
literal instructions, not its targets, a payment, or a committed effect.
The `Done` parameter identifies the same source without changing the
otherwise absent `Done` identity fields. This is available for both priority
and resolution-time offers. No `Native` row or reply changes.

A type choice, such as choosing a creature type, is a restricted
`StaticList_SubTypes` or `StaticList_CardTypes` list when every offered type
has an enum value. When at least one does not, such as `Dalek`, the two
modes differ:

- `ForgeText` sends every offered type as a [named label
  choice](#named-label-choice), one `Choice` parameter per type, labelled by
  Forge's type name. A chosen type with an enum value records the same
  `ChoiceResult` and `LinkInfo` as the enum-list form. Forge applies a chosen
  type without an enum value, but no annotation names it to the client;
- `Native` keeps the restricted enum list and leaves out the types without an
  enum value, which the player cannot choose.

Under `Native` this is an accepted limit, and no fix is planned. A creature
type choice offers only the types that have a `SubType` enum value. 17 of
Forge's creature types have none: Astartes, C'tan, Custodes, Cyberman, Dalek,
Echidna, Employee, Gamer, Guest, Hedgehog, Inquisitor, Mindless-One, Necron,
Primarch, Synth, Time Lord and Tyranid. Each comes only from card sets the
Arena client does not include today, so no card that head can show has one of
these types. Sending the choice as a label list instead would turn every
unrestricted creature type choice into a list of every type, since the full
list always includes these 17. The Web head uses `ForgeText` and offers every
type. The gate lines for the prompt option gap this leaves cite #937.

A card type choice in either mode leaves out Forge's `Stickers` type, the
type Forge gives sticker sheets. Sticker sheets are not cards and have no
characteristics (CR 123.2), so no object has that type and no choice is lost.
Every Comprehensive Rules card type has an enum value.

A choice that shows fewer than two types is answered without a prompt, unless
the choice is optional and shows one type: under `Native`, the one type with
an enum value, or Forge's first type when none has one. A timeout falls back
to the first type shown.

- Owner: `CostChoicePresentation`, `CastingTimeOptionsBuilder`, `StaticChoiceWindowMaterializer`, `StaticChoiceCoordinator.chooseSomeType`, `MatchStaticChoiceInteractionRuntime`

### Vote

A vote is sent as a modal `CastingTimeOptionsReq`: one `Modal` option per
choice, selected by its `grpId`, and an outer prompt with a
`NonLocalizedString` parameter `choiceKind` set to `vote`. A vote has
`allowCancel=No` and no undo, and records no selected-mode marker on the
source. When abstaining is allowed the request's minimum is `0`, and an empty
response, or a timeout, abstains.

- Owner: `ModalChoiceWindowMaterializer`, `ModalChoiceWindowCapture`, `MatchModalChoiceRuntime`

### Entity choice through SelectTargetsReq

A Forge choice among game entities that is not targeting and has no client
prompt, such as choosing permanents and players to proliferate, or a choice
among creatures and players, is sent through the `SelectTargetsReq`
lifecycle. Candidates are the shown, selectable permanents by instance ID and
players by seat ID. An optional choice accepts an empty submission. Because
nothing is being targeted, the state carries no `PlayerSelectingTargets` or
`PlayerSubmittedTargets` rows. A mandatory choice has `allowCancel=No` and no
undo, and a `CancelActionReq` leaves it pending. An optional choice, one
that pays a cost and one announced while a spell or activated ability is being
put on the stack have `allowCancel=Abort`; cancelling backs out.

A card choice whose prompt family cannot hold every option Forge offers, such
as a reveal choice with a candidate outside the reveal and the public zones,
is sent this way over every option instead. When an option has no entity the
chooser can see, the choice is a named label choice over every option's label.

- Owner: `MatchCompatibilityCostSelectionRuntime`, `MatchTargetingInteractionRuntime`, `BundleBuilder`, `TargetingCoordinator.askPlainChoice`

### Named label choice

A Forge choice between labels that has no client prompt, such as a named
option or a finite list of numbers, is sent as a `SelectNReq` with
`Resolution` for both contexts, `listType=Dynamic`,
`idType=PromptParameterIndex` and one-based `ids`. The inner prompt carries
one `NonLocalizedString` parameter named `Choice` per option, aligned with
`ids`. The response selects the option by its index.

For an optional label selection, `minSel=0` and an empty response declines,
even if there is only one label. For example, declining the choice of opponent
for Wall of Shards' upkeep declines the life payment.

For a mode choice, a choice between an effect's named options, a dungeon or
room, and a card from outside the game, `sourceId` names what asks, as Forge's stack has it at that
moment:

- an activated or triggered ability on the stack, by its own instance;
- a trigger being put on the stack, which chooses its modes before Forge's
  stack lists it: the trigger is shown on top of the stack with the request,
  as for a modal request, and keeps that instance until it resolves. If no
  mode is chosen it is deleted;
- otherwise the card: a spell, an ability not yet activated, or a static or
  replacement effect.

Color, type, number, pile, bid, parity and search-zone choices, two-way choices
such as tap or untap, and confirmations with Forge's own labels name the card,
also when an ability on the stack asks.

A Forge mode choice whose options the client card data does not list as modes
of the choosing ability uses the same request, labelled by each option's Forge
description, instead of a modal `CastingTimeOptionsReq`. Client modes count
for the ability only when their number matches its options. Each repetition of
Torment of Hailfire or Rottenmouth Viper asks the player this way whether to
face the sacrifice or the discard, then asks for that payment. In this form:

- a choice that may repeat a mode is asked one pick at a time, each pick
  required until the minimum is reached and optional after it, all within one
  timeout; once it passes, the remaining required picks take the default;
- a choice whose modes spend a budget, such as a season's paw points, offers
  each pick only the modes that still fit it, and stops once none does;
- a cast-time choice by the player who cast it has `allowCancel=Abort`, and
  cancelling it backs out of the cast as on the modal request;
- a vote carries no vote marker, and a timeout on an optional vote abstains;
- `ForgeAiPolicy` gets no Forge mode context for the choice, so automated play
  answers it like any other label choice.

- Owner: `AskingAbility`, `StagedTriggers`, `StaticChoiceWindowMaterializer.buildRequest`, `StaticChoiceWindowCapture`, `MatchStaticChoiceInteractionRuntime`, `ModalChoicePromptAdapter`

### Controlled player

While one seat controls another player (CR 723), such as during a turn
granted by Emrakul, the Promised End or Mindslaver, the controlling seat makes
that player's decisions:

- the controlled player's priority windows go to the controlling seat as an
  `ActionsAvailableReq` listing the controlled player's actions, paid with
  that player's resources (CR 723.5a); phase stops are the controlling seat's
  own-turn stops;
- the controlled player's hand zone lists the controlling seat as a viewer,
  and their hand cards and any card they may look at, such as their top
  library card, are sent to the controlling seat as objects with that seat
  among the `viewers` (CR 723.4);
- when control ends, those objects are sent to the controlling seat again
  without their card identity.

Face-down permanents the controlled player controls keep their usual viewers.

- Owner: `PriorityLoopCoordinator`, `ActionMapper`, `SnapshotCapture`, `ZoneMapper`

## Maintaining this map

When a protocol page adds, removes or changes a Contract statement, or a
change moves the code that emits an entity, update the entity's row and
exceptions in the same change.

1. **Find the owner from code.** For an annotation, the builder that adds its
   `AnnotationType` and the code that retires persistent rows. For a prompt,
   the code that builds the request and the code that admits its response.
   Name classes, or `Class.member` when one member owns the behavior. The
   lint checks every owner symbol exists in main code.
2. **Check each Contract statement against the owner.** Read the code path
   that produces each field, identity and ordering the statement names.
3. **Record only exceptions.** A statement the code meets needs no entry. A
   branch the code never produces is `absent`; a shape the contract rules out
   is `diverges`; a deliberate alternative is `compat`. Never delete a
   protocol statement to clear an exception.
4. **Cite proof where it exists.** Add `protocol: <ID>` to a test or
   conformance contract only when that check would fail if the statement were
   violated. Code reading is not proof; it leaves the statement uncovered.
5. **Set the entity status** from the exceptions.
