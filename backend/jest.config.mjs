export default {
  testEnvironment: "node",
  transform: {
    "^.+\\.tsx?$": [
      "ts-jest",
      {
        // TS151002 asks for isolatedModules with module node16, but that mode leaves Prisma's dynamic import()
        // unconverted, which Jest can't run; the full type-checking mode used here handles node16 fine
        diagnostics: { ignoreCodes: [151002] },
      },
    ],
  },
  moduleNameMapper: {
    "^(\\.{1,2}/.*)\\.js$": "$1",
  },
  roots: ["<rootDir>/src", "<rootDir>/tests"],
  // The NFR tests time the app, so they run on their own: npm run test:nfr (jest.nfr.config.mjs)
  testPathIgnorePatterns: ["/node_modules/", "/tests/nfr/"],
  collectCoverageFrom: ["src/**/*.ts"],
  collectCoverage: true,
  coverageDirectory: "coverage",
  coverageReporters: ["text", "lcov", "html", "text-summary"],
  coveragePathIgnorePatterns: [
    "/node_modules/",
    "/dist/",
    "/coverage/",
    "/src/generated/",
  ],
};
