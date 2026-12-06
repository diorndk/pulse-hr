---
name: code-standard
description: Writes clean, idiomatic, production-grade code tailored to the specific programming language and framework conventions of the project (Java, Go, TypeScript, etc.). Use whenever generating or refactoring source code.
---

# Code Standard

Before writing code, identify the primary language, runtime version, and existing project conventions (`pom.xml`, `build.gradle`, `go.mod`, `package.json`, etc.). Apply the language-specific rules below strictly—never force patterns from one language onto another.

## General Principles (All Languages)
- Follow existing project formatting, folder layout, and dependency choices.
- Prefer explicit, readable control flow over clever one-liners.
- Keep functions focused on a single responsibility and handle errors explicitly at the appropriate boundary.

## Language-Specific Idioms

### Java (Java 17/21+ & Spring Boot)
- **Modern Java Features:** Use `record` for immutable data carriers/DTOs, `sealed` interfaces/classes for restricted hierarchies, `switch` expressions, and `var` only when the type is obvious on the right-hand side.
- **Null Safety:** Never return `null` from collections (return empty collections). Use `Optional` strictly as a return type for potentially absent single values—never as method parameters or fields.
- **Dependency Injection:** Always use constructor injection (`private final` fields); avoid field injection (`@Autowired` on fields).
- **Resource & Exception Management:** Use `try-with-resources` for `AutoCloseable` objects. Throw meaningful domain/runtime exceptions instead of catching generic `Exception` silently.

### Go (Golang)
- **Idiomatic Simplicity:** Accept interfaces, return concrete structs. Define small, single-method or minimal interfaces at the consumer side, not the producer side.
- **Error Handling:** Always check and handle errors immediately (`if err != nil`). Wrap errors with context using `fmt.Errorf("action failed: %w", err)`. Never ignore errors with `_` unless explicitly justified.
- **Concurrency & Context:** Pass `context.Context` as the first parameter (`ctx context.Context`) for I/O, network, or cancellable operations. Never store `context.Context` inside a struct.
- **Naming & Structure:** Follow standard Go naming (`MixedCaps`, short receiver names like `s *Service`, no `Get` prefix on getters—use `User()` instead of `GetUser()`). Avoid Java-style `util` or `helper` package dumping grounds.

### TypeScript / JavaScript
- Enable and respect strict typing; avoid `any` (use `unknown` with type narrowing when types are dynamic).
- Prefer `const`, immutability, and `async/await` over raw promise chains.
- Keep types/interfaces colocated with their domain or exported cleanly without circular dependencies.