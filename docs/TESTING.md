# Testing and mutation testing

## Routine checks

Run the Go bridge checks from `pc-bridge/`:

```sh
go vet ./...
go test -race ./...
go build ./...
```

The signaling Worker currently has a syntax check in CI (`node --check worker.js`). Android unit tests and lint run with `./gradlew testDebugUnitTest lintDebug --no-daemon` from `android/`.

## Go mutation testing

The repository has ordinary Go tests, but no mutation testing configured. Use [`mutago`](https://github.com/quality-gates/mutago) locally for the Go bridge. It changes production Go code in small ways and reruns the tests to see whether they catch each change. It is not currently part of CI because it runs the suite repeatedly and can take much longer than the normal checks.

Install a pinned version (mutago requires Go 1.26 or newer):

```sh
go install github.com/quality-gates/mutago/v2/cmd/mutago@v2.10.46
```

Then run it from `pc-bridge/`:

```sh
mutago --coverage ./...
```

Review every escaped mutant. Add or improve a test when the behavior matters; document a survivor as intentional only when the mutation is equivalent or the behavior is deliberately unspecified. Do not use a mutation score as a substitute for code review, security testing, or end-to-end testing. Start without a score threshold; establish a baseline before considering a gate. Mutation testing only applies to Go code here and does not check Kotlin or JavaScript.
