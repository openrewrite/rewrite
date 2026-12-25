/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.docker.trait;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Cursor;
import org.openrewrite.DocumentExample;
import org.openrewrite.docker.DockerParser;
import org.openrewrite.docker.tree.Docker;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.docker.Assertions.docker;

class DockerFromTest implements RewriteTest {

    @DocumentExample
    @Test
    void matchesSimpleImage() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() ->
            new DockerFrom.Matcher().imageName("ubuntu").asVisitor((image, ctx) -> {
                assertThat(image.getImageName()).contains("ubuntu");
                assertThat(image.getTag()).contains("20.04");
                assertThat(image.getDigest()).isEmpty();
                assertThat(image.getPlatform()).isNull();
                assertThat(image.getStageName()).isNull();
                assertThat(image.isScratch()).isFalse();
                assertThat(image.isUnpinned()).isFalse();
                return SearchResult.found(image.getTree());
            })
          )),
          docker(
            """
              FROM ubuntu:20.04
              RUN apt-get update
              """,
            """
              ~~>FROM ubuntu:20.04
              RUN apt-get update
              """
          )
        );
    }

    @Nested
    class Accessors implements RewriteTest {

        @Test
        void extractsAllComponents() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getImageName()).contains("my.registry.com/library/ubuntu");
                    assertThat(image.getTag()).contains("22.04");
                    assertThat(image.getDigest()).isEmpty();
                    assertThat(image.getPlatform()).isEqualTo("linux/amd64");
                    assertThat(image.getStageName()).isEqualTo("builder");
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM --platform=linux/amd64 my.registry.com/library/ubuntu:22.04 AS builder
                  RUN apt-get update
                  """,
                """
                  ~~>FROM --platform=linux/amd64 my.registry.com/library/ubuntu:22.04 AS builder
                  RUN apt-get update
                  """
              )
            );
        }

        @Test
        void extractsDigest() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getImageName()).contains("ubuntu");
                    assertThat(image.getTag()).isEmpty();
                    assertThat(image.getDigest()).contains("sha256:abc123def456");
                    assertThat(image.isUnpinned()).isFalse();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ubuntu@sha256:abc123def456
                  """,
                """
                  ~~>FROM ubuntu@sha256:abc123def456
                  """
              )
            );
        }

        @Test
        void extractsTagAndDigest() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getImageName()).contains("ubuntu");
                    assertThat(image.getTag()).contains("20.04");
                    assertThat(image.getDigest()).contains("sha256:abc123");
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ubuntu:20.04@sha256:abc123
                  """,
                """
                  ~~>FROM ubuntu:20.04@sha256:abc123
                  """
              )
            );
        }

        @Test
        void identifiesScratchImage() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isScratch()).isTrue();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM scratch
                  COPY app /app
                  """,
                """
                  ~~>FROM scratch
                  COPY app /app
                  """
              )
            );
        }

        @Test
        void identifiesUnpinnedImageWithLatestTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isUnpinned()).isTrue();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM alpine:latest
                  """,
                """
                  ~~>FROM alpine:latest
                  """
              )
            );
        }

        @Test
        void identifiesUnpinnedImageWithNoTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isUnpinned()).isTrue();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM alpine
                  """,
                """
                  ~~>FROM alpine
                  """
              )
            );
        }

        @Test
        void pinnedByDigestIsNotUnpinned() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isUnpinned()).isFalse();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM alpine@sha256:abc123
                  """,
                """
                  ~~>FROM alpine@sha256:abc123
                  """
              )
            );
        }

        @Test
        void digestPinnedImageIsDigestPinned() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isDigestPinned()).isTrue();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ubuntu:20.04@sha256:abc123
                  """,
                """
                  ~~>FROM ubuntu:20.04@sha256:abc123
                  """
              )
            );
        }

        @Test
        void taggedImageWithoutDigestIsNotDigestPinned() {
            // Distinct from isUnpinned(): a specific tag is "pinned" by tag but not by digest.
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isDigestPinned()).isFalse();
                    assertThat(image.isUnpinned()).isFalse();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  """,
                """
                  ~~>FROM ubuntu:20.04
                  """
              )
            );
        }

        @Test
        void detectsQuoteStyle() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getQuoteStyle()).isNotNull();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM "ubuntu:20.04"
                  """,
                """
                  ~~>FROM "ubuntu:20.04"
                  """
              )
            );
        }
    }

    @Nested
    class EnvironmentVariables implements RewriteTest {

        @Test
        void preservesUnbracedVariableForm() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getTag()).contains("$TAG");
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ubuntu:$TAG
                  """,
                """
                  ~~>FROM ubuntu:$TAG
                  """
              )
            );
        }
    }

    @Nested
    class Matching implements RewriteTest {

        @Test
        void matchesWithWildcard() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("ubuntu").tag("*").asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  FROM alpine:latest
                  """,
                """
                  ~~>FROM ubuntu:20.04
                  FROM alpine:latest
                  """
              )
            );
        }

        @Test
        void matchesPlatform() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().platform("linux/amd64").asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM --platform=linux/amd64 ubuntu:20.04
                  FROM --platform=linux/arm64 ubuntu:20.04
                  FROM ubuntu:20.04
                  """,
                """
                  ~~>FROM --platform=linux/amd64 ubuntu:20.04
                  FROM --platform=linux/arm64 ubuntu:20.04
                  FROM ubuntu:20.04
                  """
              )
            );
        }

        @Test
        void matchesPlatformWithWildcard() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().platform("linux/*").asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM --platform=linux/amd64 ubuntu:20.04
                  FROM --platform=linux/arm64 ubuntu:20.04
                  FROM --platform=windows/amd64 ubuntu:20.04
                  """,
                """
                  ~~>FROM --platform=linux/amd64 ubuntu:20.04
                  ~~>FROM --platform=linux/arm64 ubuntu:20.04
                  FROM --platform=windows/amd64 ubuntu:20.04
                  """
              )
            );
        }
    }

    @Nested
    class Filters implements RewriteTest {

        @Test
        void excludesScratch() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().excludeScratch().asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM scratch
                  COPY app /app

                  FROM alpine:latest
                  RUN apk update
                  """,
                """
                  FROM scratch
                  COPY app /app

                  ~~>FROM alpine:latest
                  RUN apk update
                  """
              )
            );
        }

        @Test
        void onlyUnpinnedImages() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().onlyUnpinned().asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM alpine:latest
                  FROM ubuntu:20.04
                  FROM nginx
                  FROM debian@sha256:abc123
                  """,
                """
                  ~~>FROM alpine:latest
                  FROM ubuntu:20.04
                  ~~>FROM nginx
                  FROM debian@sha256:abc123
                  """
              )
            );
        }

        @Test
        void combinedFilters() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher()
                  .imageName("ubuntu")
                  .excludeScratch()
                  .asVisitor((image, ctx) -> SearchResult.found(image.getTree()))
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  FROM ubuntu:22.04
                  FROM alpine:latest
                  """,
                """
                  ~~>FROM ubuntu:20.04
                  ~~>FROM ubuntu:22.04
                  FROM alpine:latest
                  """
              )
            );
        }
    }

    @Nested
    class MultiStage implements RewriteTest {

        @Test
        void matchesSpecificStages() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("golang").asVisitor((image, ctx) -> {
                    assertThat(image.getStageName()).isEqualTo("builder");
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM golang:1.21 AS builder
                  RUN go build -o app .

                  FROM alpine:latest
                  COPY --from=builder /app /app
                  """,
                """
                  ~~>FROM golang:1.21 AS builder
                  RUN go build -o app .

                  FROM alpine:latest
                  COPY --from=builder /app /app
                  """
              )
            );
        }

        @Test
        void matchesAllStages() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM golang:1.21 AS builder
                  FROM alpine:latest AS runtime
                  FROM scratch
                  """,
                """
                  ~~>FROM golang:1.21 AS builder
                  ~~>FROM alpine:latest AS runtime
                  ~~>FROM scratch
                  """
              )
            );
        }
    }

    @Nested
    class DigestMatching implements RewriteTest {

        @Test
        void matchesDigestPattern() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().digest("sha256:*").asVisitor((image, ctx) ->
                  SearchResult.found(image.getTree())
                )
              )),
              docker(
                """
                  FROM ubuntu@sha256:abc123
                  FROM alpine:latest
                  """,
                """
                  ~~>FROM ubuntu@sha256:abc123
                  FROM alpine:latest
                  """
              )
            );
        }
    }

    @Nested
    class Mutation implements RewriteTest {

        @Test
        void withTagUpgradesTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("ubuntu").tag("20.04").asVisitor((image, ctx) ->
                  image.withTag("22.04"))
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  """,
                """
                  FROM ubuntu:22.04
                  """
              )
            );
        }

        @Test
        void withTagPreservesDigest() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("nginx").tag("1.20").asVisitor((image, ctx) ->
                  image.withTag("1.25"))
              )),
              docker(
                """
                  FROM nginx:1.20@sha256:abc123
                  """,
                """
                  FROM nginx:1.25@sha256:abc123
                  """
              )
            );
        }

        @Test
        void withImageReferenceReplacesWholeReference() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("ubuntu").asVisitor((image, ctx) ->
                  image.withImageReference("alpine:3.19"))
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  """,
                """
                  FROM alpine:3.19
                  """
              )
            );
        }

        @Test
        void withImageReferenceCanRemoveTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().imageName("ubuntu").tag("20.04").asVisitor((image, ctx) ->
                  image.withImageReference("ubuntu"))
              )),
              docker(
                """
                  FROM ubuntu:20.04
                  """,
                """
                  FROM ubuntu
                  """
              )
            );
        }
    }

    @Nested
    class RegistryAndVariables implements RewriteTest {

        @Test
        void registryPortIsNotMisSplitIntoTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getImageName()).contains("registry.example.com:5000/app");
                    assertThat(image.getTag()).isEmpty();
                    assertThat(image.isUnpinned()).isTrue();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM registry.example.com:5000/app
                  """,
                """
                  ~~>FROM registry.example.com:5000/app
                  """
              )
            );
        }

        @Test
        void registryPortWithTag() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.getImageName()).contains("registry.example.com:5000/app");
                    assertThat(image.getTag()).contains("1.2");
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM registry.example.com:5000/app:1.2
                  """,
                """
                  ~~>FROM registry.example.com:5000/app:1.2
                  """
              )
            );
        }

        @Test
        void envVarOnlyImageIsConsideredPinned() {
            rewriteRun(
              spec -> spec.recipe(RewriteTest.toRecipe(() ->
                new DockerFrom.Matcher().asVisitor((image, ctx) -> {
                    assertThat(image.isUnpinned()).isFalse();
                    assertThat(image.getUnpinnedReason()).isEmpty();
                    return SearchResult.found(image.getTree());
                })
              )),
              docker(
                """
                  FROM ${BASE_IMAGE}
                  """,
                """
                  ~~>FROM ${BASE_IMAGE}
                  """
              )
            );
        }
    }

    @Nested
    class ResolveArgs {

        @CsvSource(delimiter = '|', value = {
          "'FROM python:3.8' | python:3.8",
          "'ARG V=3.8\nFROM python:${V}-slim' | python:3.8-slim",
          "'ARG V=3.8\nFROM python:$V' | python:3.8",
          "'ARG BASE=python:3.8\nFROM ${BASE} AS build' | python:3.8",
          "'ARG BASE=\"python:3.8\"\nFROM ${BASE}' | python:3.8",
          "'ARG V=3.8\nFROM \"python:${V}\"' | python:3.8",
          "'ARG REGISTRY=example.com:5000\nARG DIGEST=sha256:abc\nFROM ${REGISTRY}/python:3.8@${DIGEST}' | example.com:5000/python:3.8@sha256:abc",
          "'ARG V=3.8\nARG BASE=python:${V}\nFROM ${BASE}' | python:3.8",
          "'ARG VARIANT=\"\"\nFROM python:3.8${VARIANT}' | python:3.8",
          "'FROM python:${V:-3.8}' | python:3.8",
          "'ARG V=3.9\nFROM python:${V:-3.8}' | python:3.9",
          "'ARG V=\"\"\nFROM python:${V:-3.8}' | python:3.8",
        })
        @ParameterizedTest
        void readsDefaults(String dockerfile, String expected) {
            DockerFrom image = lastFrom(dockerfile).resolveArgs().orElseThrow();
            assertThat(image.getImageName().orElseThrow() +
              image.getTag().map(t -> ":" + t).orElse("") +
              image.getDigest().map(d -> "@" + d).orElse("")).isEqualTo(expected);
        }

        @ValueSource(strings = {
          "FROM python:${V}",
          "ARG V\nFROM python:${V}",
          "ARG V=3.8\nARG V\nFROM python:${V}",
          "ARG V=${OTHER}\nFROM python:${V}",
          "ARG BASE=\"\"\nFROM ${BASE}",
          "ARG V=3.8\nFROM python:${V:+3.9}",
          // An argument of a stage is not visible to the FROM of a later one.
          "FROM scratch\nARG V=3.8\nFROM python:${V}",
        })
        @ParameterizedTest
        void isEmptyWithoutDefault(String dockerfile) {
            assertThat(lastFrom(dockerfile).resolveArgs()).isEmpty();
        }

        private DockerFrom lastFrom(String dockerfile) {
            Docker.File file = (Docker.File) DockerParser.builder().build().parse(dockerfile).findFirst().orElseThrow();
            Docker.Stage stage = file.getStages().get(file.getStages().size() - 1);
            Cursor root = new Cursor(null, Cursor.ROOT_VALUE);
            return new DockerFrom(new Cursor(new Cursor(new Cursor(root, file), stage), stage.getFrom()));
        }
    }
}
