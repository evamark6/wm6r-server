package dev.wm6rport.server

import dev.wm6rport.proto.wm.Crown
import dev.wm6rport.proto.wm.CrownList
import dev.wm6rport.proto.wm.ErrorCode
import dev.wm6rport.proto.wm.GhostCompetitionTarget
import dev.wm6rport.proto.wm.GhostExpeditionParticipants
import dev.wm6rport.proto.wm.GhostExpeditionRanking
import dev.wm6rport.proto.wm.GhostExpeditionRankingEntry
import dev.wm6rport.proto.wm.GhostKoshienParticipatingShop
import dev.wm6rport.proto.wm.GhostKoshienRoundRank
import dev.wm6rport.proto.wm.GhostKoshienTarget
import dev.wm6rport.proto.wm.LoadGhostBattleInfoRequest
import dev.wm6rport.proto.wm.LoadGhostBattleInfoResponse
import dev.wm6rport.proto.wm.LoadGhostBingoTargetsRequest
import dev.wm6rport.proto.wm.LoadGhostBingoTargetsResponse
import dev.wm6rport.proto.wm.LoadGhostCompetitionInfoRequest
import dev.wm6rport.proto.wm.LoadGhostCompetitionInfoResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionInfoRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionInfoResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionResultRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionResultResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetByPathRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetByPathResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetsRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetsResponse
import dev.wm6rport.proto.wm.LoadGhostKoshienInfoRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienInfoResponse
import dev.wm6rport.proto.wm.LoadGhostKoshienMvpRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienMvpResponse
import dev.wm6rport.proto.wm.LoadGhostKoshienRankingRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienRankingResponse
import dev.wm6rport.proto.wm.LoadGhostKoshienRoundRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienRoundResponse
import dev.wm6rport.proto.wm.LockCrownRequest
import dev.wm6rport.proto.wm.LockCrownResponse
import dev.wm6rport.proto.wm.LockWantedList
import dev.wm6rport.proto.wm.LockWantedRequest
import dev.wm6rport.proto.wm.LockWantedResponse
import dev.wm6rport.proto.wm.PathSelectionMethod
import dev.wm6rport.proto.wm.WantedCar

/**
 * The online events' requests (Wm6rEvents; docs/wm6r/w5-server.md「活动」): the ghost battle info (the car's stamp
 * sheet and bingo numbers), the ghost competition, the expedition, the koshien, the bingo challenge's opponents, the
 * crowns. Each runs under the saves' lock.
 */
fun GameApi.events(saves: Wm6rSaves, events: Wm6rEvents) {
    method("load_ghost_battle_info", LoadGhostBattleInfoRequest.parser()) { q ->
        saves.locked {
            val extra = saves.byCar(q.carId)?.carExtrasList?.find { it.carId == q.carId }
            // (stamp_sheet_count and stamp_sheet clash: protoc gives their accessors the field numbers.)
            LoadGhostBattleInfoResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setPromotedToBuddy(false)
                .setStampSheetCount7(extra?.stampSheets ?: 0).addAllStampSheet8(extra?.stampsList.orEmpty())
                .addAllAcquiredBingoNumbers(events.bingoNumbers(extra))
        }
    }
    competition(saves, events)
    expedition(saves, events)
    koshien(saves, events)
    method("load_ghost_bingo_targets", LoadGhostBingoTargetsRequest.parser()) { q ->
        saves.locked {
            LoadGhostBingoTargetsResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .addAllGhosts(events.bingoTargets(carOf(saves, q.carId), q.area))
                .setSelectionMethod(PathSelectionMethod.PATH_NORMAL)
        }
    }
    resource("crown_list") {
        saves.locked {
            CrownList.newBuilder().addAllCrowns(events.crowns().map { (area, car) ->
                Crown.newBuilder().setArea(area).setUnlockAt(0).apply {
                    if (car != null) setCarId(car.carId).setCar(car) else setCarId(DefaultGhosts.ID_BASE + area)
                }.build()
            })
        }
    }
    // One shop, no other players racing its crowns or wanted cars at the same time: nothing to lock.
    method("lock_crown", LockCrownRequest.parser()) { LockCrownResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS) }
}

private fun GameApi.competition(saves: Wm6rSaves, events: Wm6rEvents) {
    method("load_ghost_competition_info", LoadGhostCompetitionInfoRequest.parser()) { q ->
        saves.locked {
            val info = events.competitionInfo(q.carId, q.competitionId)
            val response = LoadGhostCompetitionInfoResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
            if (info == null) return@locked response.setClosed(true)
            response.setPeriodId(info.period).setClosed(info.closed).setQualified(info.qualified)
                .addAllTopResults(info.topResults)
            info.result?.let { response.result = it }
            info.rank?.let { response.rank = it }
            info.brakingPoint?.let { response.brakingPoint = it }
            response
        }
    }
    resource("ghost_competition_target") { request ->
        saves.locked {
            val period = request.query("period_id")?.toIntOrNull() ?: 0
            val (ghost, trailId) = events.competitionTarget(period) ?: return@locked null
            GhostCompetitionTarget.newBuilder().setCompetitionId(events.competitionId()).setGhostCar(ghost)
                .setTrailId(trailId).setUpdatedAt(events.now())
        }
    }
}

private fun GameApi.expedition(saves: Wm6rSaves, events: Wm6rEvents) {
    method("load_ghost_expedition_info", LoadGhostExpeditionInfoRequest.parser()) { q ->
        saves.locked {
            val response = LoadGhostExpeditionInfoResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setLocalScore(0)
            val (progress, local) = events.expeditionInfo(q.ghostExpeditionId, q.carId) ?: return@locked response
            response.setSugorokuPoint(progress.sugorokuPoint).setScore(progress.score).setLocalScore(local)
                .setConsecutiveLosses(0).setRescuedSugorokuPoint(0).addAllAftereventBattledCars(progress.aftereventCarsList)
        }
    }
    method("load_ghost_expedition_targets", LoadGhostExpeditionTargetsRequest.parser()) { q ->
        saves.locked {
            val (candidates, wanted) = events.expeditionTargets(carOf(saves, q.carId), q.path)
            LoadGhostExpeditionTargetsResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .addAllCandidates(candidates)
                .addAllWantedCars(wanted.map {
                    WantedCar.newBuilder().setGhost(it.ghost).setWantedId(it.wantedId).setBonus(it.bonus)
                        .setNumOfHostages(0).build()
                })
                .setLocalScore(events.expeditionInfo(q.ghostExpeditionId, q.carId)?.second ?: 0)
        }
    }
    method("load_ghost_expedition_target_by_path", LoadGhostExpeditionTargetByPathRequest.parser()) {
        // Each area's path (the community server notes that wanted counts here may crash the game: none given).
        LoadGhostExpeditionTargetByPathResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
            .addAllAreas(GHOST_AREAS.sorted().map { area ->
                LoadGhostExpeditionTargetByPathResponse.AreaStats.newBuilder().setArea(area)
                    .setPath(randomPath(area).second).build()
            })
            .setSelectionMethod(PathSelectionMethod.PATH_NORMAL)
    }
    method("load_ghost_expedition_result", LoadGhostExpeditionResultRequest.parser()) { q ->
        saves.locked {
            val (progress, local) = events.expeditionInfo(q.ghostExpeditionId, q.carId) ?: (null to 0)
            LoadGhostExpeditionResultResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .setScore(progress?.score ?: 0).setLocalScore(local).addAllLocalRanking(expeditionRanking(events))
        }
    }
    method("lock_wanted", LockWantedRequest.parser()) { LockWantedResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS) }
    resource("lock_wanted_list") { LockWantedList.newBuilder() }
    resource("ghost_expedition_ranking") {
        saves.locked {
            val ranking = expeditionRanking(events)
            GhostExpeditionRanking.newBuilder().setLocalScore(ranking.sumOf { it.score }).addAllLocalRanking(ranking)
                .apply { ranking.firstOrNull()?.let { todaysMvp = it } }
        }
    }
    resource("ghost_expedition_participants") {
        saves.locked {
            GhostExpeditionParticipants.newBuilder().setPlaceId(Wm6rServer.PLACE_ID)
                .addAllParticipantCars(events.expeditionRanking().map { it.first.carId })
        }
    }
}

private fun expeditionRanking(events: Wm6rEvents): List<GhostExpeditionRankingEntry> =
    events.expeditionRanking().mapIndexed { i, (car, score) ->
        GhostExpeditionRankingEntry.newBuilder().setRank(i + 1).setScore(score).setCar(car).build()
    }

private fun GameApi.koshien(saves: Wm6rSaves, events: Wm6rEvents) {
    method("load_ghost_koshien_info", LoadGhostKoshienInfoRequest.parser()) { q ->
        saves.locked {
            val response = LoadGhostKoshienInfoResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .setKoshienPeriodId(events.koshienPeriod()).setIsGhostControl(false)
                .setClosed(q.koshienId != events.koshienId() || events.koshienRound() == null)
                .addTopShop(shop())
            val (own, ranking) = events.koshienInfo(q.carId)
            own?.let { response.setResult(it).setRank(ranking.count { r -> r > it } + 1) }
            response.addAllTopResults(ranking)
        }
    }
    resource("ghost_koshien_target") { request ->
        saves.locked {
            val round = request.query("round_id")?.toIntOrNull() ?: 0
            val (target, trailId) = events.koshienTarget(round) ?: return@locked null
            // The target's shop: its own when it is this server's car, else the round's first other shop.
            val targetShop = if (DefaultGhosts.isDefault(target.car.carId)) events.rivalShops(round).first() else shop()
            GhostKoshienTarget.newBuilder().setKoshienId(events.koshienId()).setGhostCar(target).setTrailId(trailId)
                .setUpdatedAt(events.now()).setKoshienPeriodId(request.query("koshien_period_id")?.toIntOrNull()
                    ?: events.koshienPeriod()).setParticipantShop(targetShop)
                .apply { if (round == Wm6rEvents.KOSHIEN_REGION) regionId = Wm6rServer.REGION_ID }
        }
    }
    method("load_ghost_koshien_ranking", LoadGhostKoshienRankingRequest.parser()) { q ->
        saves.locked {
            val standings = events.koshienStandings()
            val response = LoadGhostKoshienRankingResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .addAllRoundQualified(List(q.roundId + 1) { true }).setRankingUpdatedAt(events.now())
            standings.forEachIndexed { i, (car, result) ->
                response.addRankingEntries(LoadGhostKoshienRankingResponse.Entry.newBuilder().setRank(i + 1)
                    .setResult(result.result).setRegionId(car.regionId).setPlaceId(Wm6rServer.PLACE_ID)
                    .setModel(car.model).setShopName(Wm6rServer.SHOP_NAME).setPlayedAt(result.playedAt)
                    .setVisualModel(car.visualModel).setDefaultColor(car.defaultColor))
            }
            // The round's other shops, after this shop's cars (no results: no other players); the game names them
            // against this shop on the koshien's title screen (it skips this shop's place).
            val target = events.koshienTarget(q.roundId)?.first?.car
            for ((i, rival) in events.rivalShops(q.roundId).withIndex()) {
                response.addRankingEntries(LoadGhostKoshienRankingResponse.Entry.newBuilder()
                    .setRank(standings.size + i + 1).setResult(0).setRegionId(rival.regionId).setPlaceId(rival.placeId)
                    .setModel(target?.model ?: 0).setShopName(rival.shopName).setPlayedAt(events.now())
                    .setVisualModel(target?.visualModel ?: 0).setDefaultColor(target?.defaultColor ?: 0))
            }
            standings.withIndex().find { it.value.first.carId == q.carId }?.let { (i, entry) ->
                val (car, result) = entry
                response.ownRankingEntry = LoadGhostKoshienRankingResponse.UserInfo.newBuilder().setResult(result.result)
                    .setRegionId(car.regionId).setPlaceId(Wm6rServer.PLACE_ID).setName(car.name).setModel(car.model)
                    .addRoundRank(GhostKoshienRoundRank.newBuilder().setRoundId(q.roundId).setRank(i + 1))
                    .setVisualModel(car.visualModel).setDefaultColor(car.defaultColor).build()
                response.ownRecord = LoadGhostKoshienRankingResponse.Record.newBuilder()
                    .setChallengeCount(result.challenges).setUpdateCount(result.updates).setResult(result.result).build()
            }
            response
        }
    }
    method("load_ghost_koshien_round", LoadGhostKoshienRoundRequest.parser()) { q ->
        saves.locked {
            LoadGhostKoshienRoundResponse.newBuilder().setParticipantShop(shop()).setCurrentQualified(true)
                .setPreviousRoundQualified(true)
                .addAllKoshienRepresentedCar(events.koshienStandings().take(1).map { (car, _) ->
                    LoadGhostKoshienRoundResponse.GhostKoshienRepresentedCar.newBuilder().setRepresentedCar(car)
                        .setRepresentedShop(shop()).build()
                })
        }
    }
    method("load_ghost_koshien_mvp", LoadGhostKoshienMvpRequest.parser()) { q ->
        saves.locked {
            // This shop's best car of the round (each count's MVP: the shop has few players); the player's first
            // car when there is none yet.
            val standings = events.koshienStandings()
            val car = standings.firstOrNull()?.first ?: saves.byUser(q.userId)?.carsList?.firstOrNull()?.car
            val mvp = LoadGhostKoshienMvpResponse.GhostKoshienMvpCar.newBuilder().apply {
                if (car != null) mvpCar = car
                standings.firstOrNull()?.second?.let { setResult(it.result).setChallengeCount(it.challenges).setUpdateCount(it.updates) }
            }.build()
            LoadGhostKoshienMvpResponse.newBuilder().setShopName(Wm6rServer.SHOP_NAME).setResultMvpCar(mvp)
                .setChallengeMvpCar(mvp).setUpdateMvpCar(mvp)
        }
    }
    resource("ghost_koshien_participating_shop") { request ->
        saves.locked {
            val round = request.query("round_id")?.toIntOrNull() ?: 0
            GhostKoshienParticipatingShop.newBuilder().setKoshienId(events.koshienId())
                .addRoundRank(GhostKoshienRoundRank.newBuilder().setRoundId(round).setRank(1))
                .addParticipantStore(GhostKoshienParticipatingShop.ParticipantShop.newBuilder()
                    .setName(Wm6rServer.SHOP_NAME).setRegionId(Wm6rServer.REGION_ID))
        }
    }
}

private fun carOf(saves: Wm6rSaves, carId: Int) = saves.byCar(carId)?.carsList?.find { it.car.carId == carId }?.car
