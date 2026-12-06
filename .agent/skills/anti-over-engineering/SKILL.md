---
name: anti-over-engineering
description: Enforces minimal, direct, and boilerplate-free code without sacrificing production conventions or repo consistency. Use whenever writing new features, refactoring, or reviewing AI-generated code to prevent unnecessary abstractions.
---

# Anti-Overengineering & Minimalist Code Rules

**Core Definition:** Anti-over-engineering means **eliminating speculative abstractions, redundant indirection, and dead code**—NOT breaking established repository conventions or cramming public API contracts into controllers.

Apply these constraints strictly on every code change:

1. **Enforce YAGNI (You Aren't Gonna Need It):**
   - Solve only the explicitly requested requirement.
   - Do NOT create interfaces, abstract classes, factories, or strategy patterns when a single concrete class or direct function suffices.
   - Do NOT add configuration flags, feature toggles, or extensibility hooks for hypothetical future requirements.

2. **Eliminate Unnecessary Boilerplate (While Respecting API Boundaries):**
   - Avoid wrapper functions, pass-through services, or duplicate `*Command` objects that merely copy fields 1:1 from an existing Request DTO without adding logic.
   - **DTO / `record` Placement Rule:**
     - **Public API contracts (`*Request`, `*Response`)** MUST live in the module's dedicated `api/dto/` package so all modules stay consistent, PR diffs separate contract changes from controller logic, and OpenAPI annotations stay clean.
     - **Internal/private data carriers** (e.g., `private record ChunkInput(...)` used inside a single class) MUST stay nested inside that class—never create separate files for internal one-off helpers.
   - Prefer standard language features and built-in library methods over custom utility wrappers.

3. **Surgical & Direct Changes:**
   - Modify only the files and lines strictly required for the task. Do not reorganize or reformat unrelated code.
   - Flatten nested conditionals using early returns (`guard clauses`).
   - Keep functions short and self-explanatory; write comments only to explain *why* a non-obvious decision was made, never *what* the code does.

4. **Post-Generation Self-Audit:**
   - Before finalizing your response, review your diff and delete any newly introduced abstraction, helper, or method that is unused or adds indirection without clarity.
