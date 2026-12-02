import { Router } from "express";
import { authedUserId, requireAuth } from "../auth/requireAuth";
import { streamRoute } from "../events/streamRoute";
import { gameListStreams } from "../games/games.events";
import { getGameListEvents } from "./live";

// The Games tab's stream, mounted under /games. It lives with the live updates, not the other /games routes,
// because the tab lists tournaments too, so Games doesn't depend on Tournaments or on the live updates
export const gameListEventsRouter = Router();

// GET /games/feed/events: the Games tab as Server-Sent Events, "feed" (games and tournaments open to join) and
// "mine" (the caller's games and tournaments) first, then each again whenever it changes
gameListEventsRouter.get(
  "/feed/events",
  requireAuth,
  streamRoute(gameListStreams, async (req) => {
    const userId = authedUserId(req);
    return { key: userId, firstEvents: await getGameListEvents(userId) };
  }),
);
