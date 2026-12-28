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
package org.openrewrite.docker.search;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.docker.table.EolDockerImages;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.time.LocalDate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.docker.Assertions.docker;

class FindEndOfLifeImagesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindEndOfLifeImages(null));
    }

    @DocumentExample
    @Test
    void detectDebianBuster() {
        rewriteRun(
          spec -> spec.dataTableAsCsv(EolDockerImages.class.getName(),
            //language=csv
            """
              sourceFile,stageName,imageName,tag,eolDate,suggestedReplacement
              Dockerfile,,debian,buster,2024-06-30,"trixie (13)"
              """
          ),
          docker(
            """
              FROM debian:buster
              RUN apt-get update
              """,
            """
              ~~(`debian:buster` reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:buster
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectDebianBusterSlim() {
        rewriteRun(
          spec -> spec.dataTableAsCsv(EolDockerImages.class.getName(),
            //language=csv
            """
              sourceFile,stageName,imageName,tag,eolDate,suggestedReplacement
              Dockerfile,,debian,buster-slim,2024-06-30,"trixie (13)"
              """
          ),
          docker(
            """
              FROM debian:buster-slim
              RUN apt-get update
              """,
            """
              ~~(`debian:buster-slim` reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:buster-slim
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectDebianStretch() {
        rewriteRun(
          docker(
            """
              FROM debian:stretch
              RUN apt-get update
              """,
            """
              ~~(`debian:stretch` reached end of life on 2022-07-01. Move to trixie (13).)~~>FROM debian:stretch
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectUbuntuXenial() {
        rewriteRun(
          docker(
            """
              FROM ubuntu:16.04
              RUN apt-get update
              """,
            """
              ~~(`ubuntu:16.04` reached end of life on 2021-04-02. Move to resolute (26.04).)~~>FROM ubuntu:16.04
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectUbuntuBionic() {
        rewriteRun(
          docker(
            """
              FROM ubuntu:bionic
              RUN apt-get update
              """,
            """
              ~~(`ubuntu:bionic` reached end of life on 2023-05-31. Move to resolute (26.04).)~~>FROM ubuntu:bionic
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectAlpine3_14() {
        rewriteRun(
          docker(
            """
              FROM alpine:3.14
              RUN apk update
              """,
            """
              ~~(`alpine:3.14` reached end of life on 2023-05-01. Move to 3.25 or 3.24.)~~>FROM alpine:3.14
              RUN apk update
              """
          )
        );
    }

    @Test
    void detectPython37() {
        rewriteRun(
          docker(
            """
              FROM python:3.7
              RUN pip install flask
              """,
            """
              ~~(`python:3.7` reached end of life on 2023-06-27. Move to 3.15 or 3.14.)~~>FROM python:3.7
              RUN pip install flask
              """
          )
        );
    }

    @Test
    void detectPython37Alpine() {
        rewriteRun(
          docker(
            """
              FROM python:3.7-alpine
              RUN pip install flask
              """,
            """
              ~~(`python:3.7-alpine` reached end of life on 2023-06-27. Move to 3.15 or 3.14.)~~>FROM python:3.7-alpine
              RUN pip install flask
              """
          )
        );
    }

    @Test
    void detectNode14() {
        rewriteRun(
          docker(
            """
              FROM node:14-slim
              RUN npm install
              """,
            """
              ~~(`node:14-slim` reached end of life on 2023-04-30. Move to 26 or 24.)~~>FROM node:14-slim
              RUN npm install
              """
          )
        );
    }

    @Test
    void detectNode16() {
        rewriteRun(
          docker(
            """
              FROM node:16
              RUN npm install
              """,
            """
              ~~(`node:16` reached end of life on 2023-09-11. Move to 26 or 24.)~~>FROM node:16
              RUN npm install
              """
          )
        );
    }

    // Every tag here has to be one eol-images.yaml does not list, which are the versions it suggests moving to.
    // Once a newer version takes that place, the tag here has to follow.
    @ParameterizedTest
    @ValueSource(strings = {"debian:trixie", "ubuntu:26.04", "alpine:3.25", "python:3.15", "node:26"})
    void currentImageNotFlagged(String image) {
        rewriteRun(
          docker(
            """
              FROM %s
              RUN echo building
              """.formatted(image)
          )
        );
    }

    @Test
    void scratchImageNotFlagged() {
        rewriteRun(
          docker(
            """
              FROM scratch
              COPY app /app
              """
          )
        );
    }

    @Test
    void imageWithoutTagNotFlagged() {
        rewriteRun(
          docker(
            """
              FROM debian
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void multiStageDetectsAllEol() {
        rewriteRun(
          spec -> spec.dataTableAsCsv(EolDockerImages.class.getName(),
            //language=csv
            """
              sourceFile,stageName,imageName,tag,eolDate,suggestedReplacement
              Dockerfile,builder,node,14,2023-04-30,"26 or 24"
              Dockerfile,,debian,buster,2024-06-30,"trixie (13)"
              """
          ),
          docker(
            """
              FROM node:14 AS builder
              RUN npm run build

              FROM debian:buster
              COPY --from=builder /app /app
              """,
            """
              ~~(`node:14` reached end of life on 2023-04-30. Move to 26 or 24.)~~>FROM node:14 AS builder
              RUN npm run build

              ~~(`debian:buster` reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:buster
              COPY --from=builder /app /app
              """
          )
        );
    }

    @Test
    void mixedEolAndCurrent() {
        rewriteRun(
          spec -> spec.dataTableAsCsv(EolDockerImages.class.getName(),
            //language=csv
            """
              sourceFile,stageName,imageName,tag,eolDate,suggestedReplacement
              Dockerfile,,debian,buster,2024-06-30,"trixie (13)"
              """
          ),
          docker(
            """
              FROM debian:trixie AS builder
              RUN ./build.sh

              FROM debian:buster
              COPY --from=builder /app /app
              """,
            """
              FROM debian:trixie AS builder
              RUN ./build.sh

              ~~(`debian:buster` reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:buster
              COPY --from=builder /app /app
              """
          )
        );
    }

    @Test
    void unknownImageNotFlagged() {
        rewriteRun(
          docker(
            """
              FROM mycompany/custom-image:1.0
              RUN echo hello
              """
          )
        );
    }

    @Test
    void detectDebianByVersionNumber() {
        rewriteRun(
          docker(
            """
              FROM debian:10
              RUN apt-get update
              """,
            """
              ~~(`debian:10` reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:10
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void detectDefaultOfBuildArgument() {
        rewriteRun(
          spec -> spec.dataTableAsCsv(EolDockerImages.class.getName(),
            //language=csv
            """
              sourceFile,stageName,imageName,tag,eolDate,suggestedReplacement
              Dockerfile,,debian,buster,2024-06-30,"trixie (13)"
              """
          ),
          docker(
            """
              ARG DEBIAN_VERSION=buster
              FROM debian:${DEBIAN_VERSION}
              RUN apt-get update
              """,
            """
              ARG DEBIAN_VERSION=buster
              ~~(`debian:buster`, the default here, reached end of life on 2024-06-30. Move to trixie (13).)~~>FROM debian:${DEBIAN_VERSION}
              RUN apt-get update
              """
          )
        );
    }

    @Test
    void buildArgumentWithoutDefaultNotFlagged() {
        rewriteRun(
          docker(
            """
              ARG DEBIAN_VERSION
              FROM debian:${DEBIAN_VERSION}
              RUN apt-get update
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource({"debian,bookworm", "ubuntu,24.04", "alpine,3.23", "python,3.12", "node,22"})
    void dataListsVersionsStillInSupport(String imageName, String tag) {
        assertThat(EolImage.findMatch(imageName, tag)).isNotNull();
    }

    @Test
    void everyVersionHasSuggestedReplacement() {
        assertThat(EolImage.all())
          .isNotEmpty()
          .allSatisfy(image -> assertThat(image.getSuggestedReplacement()).isNotBlank());
    }

    @ParameterizedTest
    @MethodSource
    void detectApproachingEndOfLife(EolImage image) {
        String from = "FROM " + image.getImageName() + ":" + image.getTagPatterns().getFirst();
        rewriteRun(
          spec -> spec.recipe(new FindEndOfLifeImages(true)),
          docker(
            from,
            "~~(`%s:%s` reaches end of life on %s. Move to %s.)~~>%s".formatted(
              image.getImageName(), image.getTagPatterns().getFirst(),
              image.getEolDate(), image.getSuggestedReplacement(), from)
          )
        );
    }

    @ParameterizedTest
    @MethodSource("detectApproachingEndOfLife")
    void approachingEndOfLifeNotFlaggedByDefault(EolImage image) {
        rewriteRun(
          docker(
            "FROM " + image.getImageName() + ":" + image.getTagPatterns().getFirst()
          )
        );
    }

    // Only the data knows which versions these are on the day the test runs.
    static Stream<EolImage> detectApproachingEndOfLife() {
        LocalDate today = LocalDate.now();
        return EolImage.all().stream()
          .filter(image -> image.getEolDate().isAfter(today.plusDays(1)) &&
                           image.getEolDate().isBefore(today.plusMonths(6)));
    }
}
