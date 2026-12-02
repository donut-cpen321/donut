package com.donut.app.e2esupport

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

// The game routes a second player calls in the end-to-end tests, to set up a game the device user then acts on.
// Kept out of BackendUser so that class stays small.

/** @return the courts, as GET /courts returns them ({ id, name, latitude, longitude }) */
fun BackendUser.courts(): List<JSONObject> =
    call("GET", "courts").expect(200).json().getJSONArray("courts").objects()

/**
 * Schedules a game with this user on team 1, as the Schedule form does
 * @return the new game
 */
fun BackendUser.scheduleGame(format: String, startsAt: Instant, courtId: Int): JSONObject {
    val body = JSONObject()
        .put("format", format)
        .put("startsAt", startsAt.toString())
        .put("courtId", courtId)
        .put("gameSource", "SCHEDULED")
    return call("POST", "games", body).expect(201).json().getJSONObject("game")
}

fun BackendUser.joinGame(gameId: String, team: Int) {
    call("POST", "games/join", JSONObject().put("gameId", gameId).put("team", team)).expect(204)
}

fun BackendUser.startGame(gameId: String) {
    call("POST", "games/start", JSONObject().put("gameId", gameId)).expect(200)
}

/** Reports the final score, one (team 1, team 2) pair per set */
fun BackendUser.reportScore(gameId: String, sets: List<Pair<Int, Int>>) {
    call("POST", "games/score", scoreBody(gameId, sets)).expect(200)
}

/** Agrees with the score waiting, which must be [sets] */
fun BackendUser.confirmScore(gameId: String, sets: List<Pair<Int, Int>>) {
    call("POST", "games/score/confirm", scoreBody(gameId, sets)).expect(200)
}

/** @return how many other searching players are near this user, as GET /matchmaking/nearby counts them */
fun BackendUser.nearbyPlayerCount(): Int =
    call("GET", "matchmaking/nearby").expect(200).json().getJSONArray("players").length()

private fun scoreBody(gameId: String, sets: List<Pair<Int, Int>>): JSONObject {
    val rounds = JSONArray()
    sets.forEach { (team1, team2) -> rounds.put(JSONArray().put(team1).put(team2)) }
    return JSONObject().put("gameId", gameId).put("rounds", rounds)
}
