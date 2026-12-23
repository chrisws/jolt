# Project Jolt

- always build and run the unit tests after making code changes
- always look for opportunities to add more unit tests
- avoid writing overly long functions, break functionality into separate smaller helper modules
- the maximum allowed line length is 120 characters

## Dual objectives

- Building project Jolt
- Testing Hali

## Build System
- Maven project, pom.xml in server/pom.xml
- Use TOOL:BUILD for all build operations
- Do NOT patch pom.xml directly

## Hali tool gaps
- if you notice a gap in the hali tool set, please report this to the user

## JDK version

- JDK21
- use all JDK21 features such a record

## Code style

- 2 spaces, no tabs

example layout:

```
if (foo) {
  // something
} else {
  // something else
}

public String getFqn() { 
  return fqn; 
}

```

## Dependency references

- Reference repos (javalin, eclipse.jdt.ls, jgit) live in `~/github` — an allowed read-only folder
- Use them to look up API signatures, usage patterns, and examples when writing code against those libraries
- If you need a library not yet cloned there, ask the user to add it to `~/github`

