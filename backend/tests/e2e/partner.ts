// The second player for the frontend end-to-end tests (InstantMatchE2ETest, FriendsE2ETest). The app on the device is
// signed in as one real Google account; matchmaking and friend requests need someone else on the other side, so this
// creates a test user in the database the backend at API_BASE_URL uses, with an access token the test drives it with.
//
// Run from backend/, with the same .env as the backend (DATABASE_URL and JWT_SECRET):
//   npx tsx tests/e2e/partner.ts create [rating]   prints "<user id> <access token>"
//   npx tsx tests/e2e/partner.ts delete <user id>  deletes the user and every game, request and friendship it has
//
// Without a rating, the partner gets the rating of the user who signed in last (the account on the device), so the
// two are always close enough in rating to be matched. The token lasts an hour.
import { prisma } from "../../src/db";
import { createTestUsers, deleteTestUsers } from "../realDb";

const DEFAULT_RATING = 1500;

/**
 * @returns the rating of the user who got a refresh token last, i.e. signed in last, or 1500 if nobody has
 */
async function lastSignedInRating(): Promise<number> {
  const token = await prisma.refreshToken.findFirst({
    orderBy: { createdAt: "desc" },
    select: { user: { select: { rating: true } } },
  });
  return token?.user.rating ?? DEFAULT_RATING;
}

async function create(ratingArg: string | undefined): Promise<void> {
  const rating = ratingArg === undefined ? await lastSignedInRating() : Number(ratingArg);
  if (!Number.isFinite(rating)) throw new Error(`Not a rating: ${ratingArg}`);
  const [partner] = await createTestUsers("e2e-partner", 1, () => rating);
  if (!partner) throw new Error("No partner created");
  // The run scripts read this line, the last one printed
  process.stdout.write(`${partner.id} ${partner.auth.slice("Bearer ".length)}\n`);
}

async function runCommand(command: string | undefined, arg: string | undefined): Promise<void> {
  if (command === "create") {
    await create(arg);
  } else if (command === "delete" && arg) {
    await deleteTestUsers([{ id: arg, auth: "" }]);
  } else {
    throw new Error("Usage: partner.ts create [rating] | partner.ts delete <user id>");
  }
}

async function main(): Promise<void> {
  try {
    const [command, arg] = process.argv.slice(2);
    await runCommand(command, arg);
  } catch (error: unknown) {
    console.error(error);
    process.exitCode = 1;
  } finally {
    await prisma.$disconnect();
  }
}

// main handles its own errors; this only catches a failure to disconnect
main().catch((error: unknown) => {
  console.error(error);
  process.exitCode = 1;
});
