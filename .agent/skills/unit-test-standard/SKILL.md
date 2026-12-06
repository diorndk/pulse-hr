---
name: unit-test-standard
description: Generates thorough, maintainable, and idiomatic unit tests matching the target language's standard testing framework and patterns. Use whenever asked to write tests, increase coverage, or verify behavior.
---

# Unit Test Standard

When writing unit tests, inspect the existing test suite first to match its library versions and naming style. Test **observable behavior and edge cases**, never private implementation details.

## Core Testing Rules (All Languages)
- **Structure:** Follow **Arrange-Act-Assert (AAA)** or **Given-When-Then** clearly.
- **Isolation:** Mock only external boundaries (databases, HTTP clients, message brokers, file systems, clocks). Do not mock simple value objects or pure logic.
- **Coverage Priorities:** Always cover: (1) happy path, (2) boundary/empty/null inputs, and (3) expected error/failure paths.
- **Determinism:** Never use `Thread.sleep` / `time.Sleep`, random unseeded values, or real network calls in unit tests.

## Language-Specific Testing Standards

### Java (JUnit 5 + Mockito + AssertJ)
- **Framework:** Use JUnit 5 (`org.junit.jupiter.api.Test`), `@ExtendWith(MockitoExtension.class)`, and fluent assertions with **AssertJ** (`assertThat(...)`) if available in the project.
- **Naming:** Use descriptive method names or `@DisplayName` stating the scenario and expected outcome (e.g., `shouldThrowExceptionWhenOrderNotFound()`).
- **Parameterized Tests:** Use `@ParameterizedTest` with `@ValueSource`, `@CsvSource`, or `@MethodSource` to avoid duplicating test bodies for multiple input variations.
- **Mocking:** Prefer strict stubbing; verify critical side-effect interactions (`verify(repo).save(...)`) without over-specifying every getter call.

### Go (Standard `testing` Package)
- **Table-Driven Tests:** Default to **table-driven tests** using a slice of test case structs (`tests := []struct{ name string; ... }{...}`) executed inside `t.Run(tc.name, func(t *testing.T) { ... })`.
- **Standard Library First:** Use the standard `testing` package (`t.Errorf`, `t.Fatalf`, `t.Helper()`) or `testify/assert` & `testify/require` only if already present in `go.mod`.
- **Parallel Execution:** Add `t.Parallel()` where tests do not mutate shared global state.
- **Test Helpers:** Mark helper functions with `t.Helper()` so failure line numbers point to the actual failing test case.

### TypeScript / JavaScript (Vitest / Jest)
- Group scenarios logically with `describe` and clear `it("should ...")` blocks.
- Reset mocks cleanly (`beforeEach` / `vi.clearAllMocks()`) so state never leaks between test cases.