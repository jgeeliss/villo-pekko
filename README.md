# Villo! bike-sharing simulation

Compares two concurrency models on the same simulation:
Apache Pekko actors vs. Java virtual threads.

## Modules

| Module   | Contents                                   |
|----------|--------------------------------------------|
| `domain` | Shared rules, no concurrency, no frameworks |

## Requirements

- JDK 21 or newer (the code is compiled for Java 21)
- Maven 3.9+

## Build and test

```bash
mvn clean install
```
