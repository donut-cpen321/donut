import request from "supertest";
import { createApp } from "../../src/app";
import { prisma } from "../../src/db";
import { errorBody } from "../../src/errors";
import { Format, GameSource, GameStatus } from "../../src/generated/prisma/enums";
import { startMatchmakingJob } from "../../src/jobs/matchmaking.job";
import { claimMatch } from "../../src/matchmaking/matchmaking.repository";
import { matchmakingErrors, runMatchmaking } from "../../src/matchmaking/matchmaking.service";
import { saveRatingChanges } from "../../src/ranking/ratings.repository";
import type { EventReader } from "../mock/sseReader";
import { createTestUsers, deleteTestUsers, type TestUser } from "../realDb";
import { StreamTestServer } from "../streamServer";

// Runs matchmaking against a real database: two players queue, one run matches them, and the match must show
// everywhere the app looks for it at once: out of the queue, in both players' games, and on their live Games tab
// stream, which the app follows while searching in case the match push never arrives. Every test gets two new
// players and matches them itself (queueAndMatch), so the tests don't depend on each other or on the order they run
// in. A run matches everyone queued, and its live pushes reach only streams in its own process, so every no-mock
// test that runs matchmaking or puts players in the queue is in this file, where they run one at a time: a run in
// another worker would match the players a test here just queued. Joining and leaving the queue, and the database
// steps that must roll back when they fail, are tested here too.
process.env.JWT_SECRET = "test-jwt-secret";
jest.setTimeout(60_000);

interface GameBody {
  id: string;
  status: string;
  gameSource: string;
  players: { id: string }[];
}

interface GameListBody {
  games: GameBody[];
}

const app = createApp();
const server = new StreamTestServer();
let users: TestUser[] = [];

// Reykjavik: far from every other queued player, so the run can only match these two with each other
const farAway = { format: "EITHER", latitude: 64.1466, longitude: -21.9426 };
// Tristan da Cunha: for the queue tests, which don't run matchmaking
const spot = { format: "SINGLES", latitude: -37.07, longitude: -12.31 };

const auth = (index: number) => users.at(index)?.auth ?? "";
const firstUser = () => (users as [TestUser])[0];
const queued = (user: TestUser) => prisma.matchmakingRequest.count({ where: { userId: user.id } });

const isPendingMatch = ({ gameSource, status }: GameBody) =>
  gameSource === GameSource.MATCHED && status === GameStatus.OPEN;

// Promise chains rather than async helpers: a failed request or stream rejects the promise, which fails the test
// that awaits it

/** The player's open matched game in their games, if any */
function pendingMatchOf(index: number): Promise<GameBody | undefined> {
  return request(app)
    .get("/games/me")
    .set("Authorization", auth(index))
    .then((response) => {
      expect(response.status).toBe(200);
      return (response.body as GameListBody).games.find(isPendingMatch);
    });
}

/** Reads the stream until a "mine" event lists the player's open matched game, and returns it */
function nextMatchOn(events: EventReader): Promise<GameBody> {
  return events.next().then(({ event, data }) => {
    const match = (data as GameListBody).games.find(isPendingMatch);
    return event === "mine" && match ? match : nextMatchOn(events);
  });
}

/** Both players queue at the same spot and a run matches them; returns their pending match's ID */
function queueAndMatch(): Promise<string> {
  const queue = (index: number) => request(app).post("/matchmaking").set("Authorization", auth(index)).send(farAway);
  return queue(0)
    .then(() => queue(1))
    .then(() => runMatchmaking())
    .then(() => pendingMatchOf(0))
    .then((match) => {
      if (match === undefined) throw new Error("The players were not matched");
      return match.id;
    });
}

beforeAll(async () => {
  await server.start();
});

beforeEach(async () => {
  users = await createTestUsers("matchmaking", 2);
});

afterEach(async () => {
  server.stopWatching();
  await deleteTestUsers(users);
});

afterAll(async () => {
  await server.close();
  await prisma.$disconnect();
});

describe("Unmocked: matchmaking", () => {
  // Interface POST /matchmaking, GET /matchmaking/events, GET /games/feed/events, GET /matchmaking, GET /games/me
  // Input: two 1500-rated players queue for either format at the same place; player 1 has the Games stream open
  // Expected status code: 201 for each join, then 404 for each queue lookup
  // Expected behavior: one run matches them into one open matched singles game, takes both out of the queue in
  // the same step, and pushes the game on player 1's live stream
  // Expected output: the same game on the stream and in both players' games
  test("Shows a new match on the live stream, out of the queue and in both players' games", async () => {
    expect((await request(app).post("/matchmaking").set("Authorization", auth(0)).send(farAway)).status).toBe(201);
    expect((await request(app).post("/matchmaking").set("Authorization", auth(1)).send(farAway)).status).toBe(201);
    const events = await server.watch("/games/feed/events", users[0]?.id ?? "");
    const queue = await server.watch("/matchmaking/events", users[0]?.id ?? "");
    // Player 2 searches at the same spot, so player 1's map shows them
    const nearby = await queue.next();
    expect(nearby.event).toBe("nearby");
    expect((nearby.data as { players: unknown[] }).players).toHaveLength(1);

    await runMatchmaking();

    // Out of the queue: the map stops, pushed rather than polled
    expect((await queue.next()).event).toBe("notQueued");

    const streamed = await nextMatchOn(events);
    expect(streamed.players.map(({ id }) => id).sort()).toEqual(users.map(({ id }) => id).sort());

    for (const index of [0, 1]) {
      expect((await request(app).get("/matchmaking").set("Authorization", auth(index))).status).toBe(404);
      expect((await pendingMatchOf(index))?.id).toBe(streamed.id);
    }
  });

  // Interface POST /matchmaking
  // Input: after a match, player 2 tries to queue again while the match waits for answers
  // Expected status code: 403
  // Expected behavior: they stay out of the queue, so a second match can't be made for them
  // Expected output: ALREADY_HAS_MATCH
  test("Keeps a matched player out of the queue while the match waits", async () => {
    await queueAndMatch();

    const response = await request(app).post("/matchmaking").set("Authorization", auth(1)).send(farAway);

    expect(response.status).toBe(403);
    expect((response.body as { code: string }).code).toBe("ALREADY_HAS_MATCH");
    await expect(runMatchmaking()).resolves.not.toContainEqual(
      expect.objectContaining({ userIds: expect.arrayContaining([users[1]?.id]) }),
    );
  });

  // Interface POST /games/accept, GET /games
  // Input: after a match, both players accept it
  // Expected status code: 204 for each
  // Expected behavior: the game is booked once the second player accepts
  // Expected output: status BOOKED
  test("Books the match once both players accept", async () => {
    const matchId = await queueAndMatch();

    for (const index of [0, 1]) {
      const accepted = await request(app)
        .post("/games/accept")
        .set("Authorization", auth(index))
        .send({ gameId: matchId });
      expect(accepted.status).toBe(204);
    }

    const game = await request(app).get("/games").set("Authorization", auth(0)).query({ gameId: matchId });
    expect((game.body as { game: GameBody }).game.status).toBe(GameStatus.BOOKED);
  });
});

describe("Unmocked: matchmaking job", () => {
  // Input: two 1500-rated players queue for singles at the same remote spot; the real job is started and run once
  // now with execute(), instead of waiting for its 10-second schedule
  // Expected behavior: they are matched into one open matched singles game and taken out of the queue
  // Expected output: both players in the same new game, no queue entries left
  test("Matches compatible queued players", async () => {
    const userIds = users.map(({ id }) => id);
    for (const index of [0, 1]) {
      const joined = await request(app)
        .post("/matchmaking")
        .set("Authorization", auth(index))
        .send({ ...farAway, format: "SINGLES" });
      expect(joined.status).toBe(201);
    }

    const task = startMatchmakingJob();
    await task.execute();
    await task.stop();

    expect(await prisma.matchmakingRequest.count({ where: { userId: { in: userIds } } })).toBe(0);
    const games = await prisma.game.findMany({
      where: { players: { some: { userId: { in: userIds } } } },
      select: { format: true, gameSource: true, status: true, players: { select: { userId: true } } },
    });
    expect(games).toHaveLength(1);
    expect(games[0]).toMatchObject({ format: "SINGLES", gameSource: GameSource.MATCHED, status: GameStatus.OPEN });
    expect(games[0]?.players.map(({ userId }) => userId).sort()).toEqual([...userIds].sort());
  });
});

describe("Unmocked: POST, GET, DELETE /matchmaking and GET /matchmaking/nearby", () => {
  // Input: player 1 joins the queue, looks it up, and looks for players nearby after player 2 joins at the same spot;
  // then joins again
  // Expected status code: 201, 200, 200, then 409
  // Expected behavior: one queue entry is stored for player 1
  // Expected output: the entry as sent, player 2 on the map, then ALREADY_IN_QUEUE
  test("Queues a player once and shows the other players searching nearby", async () => {
    const auth = users[0]?.auth ?? "";
    const joined = await request(app).post("/matchmaking").set("Authorization", auth).send(spot);
    const entry = await request(app).get("/matchmaking").set("Authorization", auth);
    await request(app).post("/matchmaking").set("Authorization", users[1]?.auth ?? "").send(spot);
    const nearby = await request(app).get("/matchmaking/nearby").set("Authorization", auth);
    const again = await request(app).post("/matchmaking").set("Authorization", auth).send(spot);

    expect(joined.status).toBe(201);
    expect(joined.body.request).toMatchObject(spot);
    expect(entry.status).toBe(200);
    expect(entry.body.request).toMatchObject(spot);
    expect(nearby.status).toBe(200);
    expect(nearby.body.players).toHaveLength(1);
    expect(again.status).toBe(409);
    expect(again.body).toEqual(errorBody(matchmakingErrors.AlreadyQueued));
    expect(await queued(firstUser())).toBe(1);
  });

  // Input: a queued player leaves, looks up the queue, and leaves again
  // Expected status code: 204, 404, then 204
  // Expected behavior: the entry is deleted; leaving when not queued does nothing
  // Expected output: NOT_IN_QUEUE for the lookup
  test("Takes a player out of the queue", async () => {
    const auth = users[0]?.auth ?? "";
    await request(app).post("/matchmaking").set("Authorization", auth).send(spot);

    const left = await request(app).delete("/matchmaking").set("Authorization", auth);
    const entry = await request(app).get("/matchmaking").set("Authorization", auth);
    const again = await request(app).delete("/matchmaking").set("Authorization", auth);

    expect(left.status).toBe(204);
    expect(entry.status).toBe(404);
    expect(entry.body).toEqual(errorBody(matchmakingErrors.NotQueued));
    expect(again.status).toBe(204);
    expect(await queued(firstUser())).toBe(0);
  });
});

// Function claimMatch, saveRatingChanges
describe("Unmocked: database steps that roll back", () => {
  const userIds = () => users.map(({ id }) => id);
  const matchGame = (courtId: number) => ({
    format: Format.SINGLES,
    status: GameStatus.OPEN,
    startsAt: new Date(Date.now() + 60 * 60 * 1000),
    gameSource: GameSource.MATCHED,
    court: { connect: { id: courtId } },
    players: { create: users.map(({ id }, index) => ({ team: index + 1, user: { connect: { id } } })) },
  });

  // Input: a match of two players, only one of whom is still queued
  // Expected behavior: no game is made, and the player still queued stays queued
  // Expected output: null
  test("Doesn't claim a match when a player left the queue", async () => {
    await request(app).post("/matchmaking").set("Authorization", users[0]?.auth ?? "").send(spot);
    const court = await prisma.court.findFirstOrThrow({ select: { id: true } });

    await expect(claimMatch(userIds(), matchGame(court.id))).resolves.toBeNull();
    expect(await queued(firstUser())).toBe(1);
    expect(await prisma.gameUser.count({ where: { userId: { in: userIds() } } })).toBe(0);
  });

  // Input: a match of two queued players whose game can't be created (its court doesn't exist)
  // Expected behavior: the error is passed on, and both players are back in the queue
  // Expected output: a rejected promise
  test("Puts the players back in the queue when the game can't be created", async () => {
    for (const user of users) {
      await request(app).post("/matchmaking").set("Authorization", user.auth).send(spot);
    }

    await expect(claimMatch(userIds(), matchGame(2_000_000_000))).rejects.toThrow();
    for (const user of users) {
      expect(await queued(user)).toBe(1);
    }
  });

  // Input: a rating change for a player who isn't in the game, after one for a player who is
  // Expected behavior: the error names the player, and the first player's new rating is rolled back too
  // Expected output: a rejected transaction; player 1 still rated 1500
  test("Rolls back every rating when one can't be saved", async () => {
    const [player, outsider] = users as [TestUser, TestUser];
    const court = await prisma.court.findFirstOrThrow({ select: { id: true } });
    const game = await prisma.game.create({
      data: {
        format: Format.SINGLES,
        status: GameStatus.IN_PROGRESS,
        startsAt: new Date(),
        courtId: court.id,
        gameSource: GameSource.SCHEDULED,
        players: { create: [{ userId: player.id, team: 1 }] },
      },
    });
    const changes = users.map(({ id }) => ({ userId: id, ratingBefore: 1500, ratingAfter: 1600 }));

    await expect(prisma.$transaction((tx) => saveRatingChanges(tx, game.id, changes))).rejects.toThrow(
      `Failed to save rating change for user ${outsider.id} in game ${game.id}`,
    );
    expect(await prisma.user.findUnique({ where: { id: player.id }, select: { rating: true } })).toEqual({
      rating: 1500,
    });
  });
});
