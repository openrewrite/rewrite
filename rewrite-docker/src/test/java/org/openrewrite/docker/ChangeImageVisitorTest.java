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
package org.openrewrite.docker;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.docker.trait.DockerFrom;
import org.openrewrite.docker.tree.Docker;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.Map;

import static org.openrewrite.docker.Assertions.docker;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ChangeImageVisitorTest implements RewriteTest {

    private static final Map<String, String> CHANGES = Map.of(
      "python:3.8", "python:3.9",
      "python:3.8-slim", "python:3.9-slim",
      "python:3.8-alpine", "python:3.10-alpine",
      "python:3.8-buster", "python:3.8-bookworm",
      "python:3.8@sha256:abc", "python:3.9",
      "ruby:3.2", "ruby:3.2-dev",
      "node", "node:22",
      "example.com/openjdk:11", "example.com/eclipse-temurin:11");

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new ChangeImageVisitor<>() {
            @Override
            protected Docker.From changeImage(DockerFrom image, ExecutionContext ctx) {
                String reference = image.getImageName().orElseThrow() +
                  image.getTag().map(t -> ":" + t).orElse("") +
                  image.getDigest().map(d -> "@" + d).orElse("");
                return CHANGES.containsKey(reference) ? image.withImageReference(CHANGES.get(reference)) : image.getTree();
            }
        }));
    }

    @Test
    void defaultReadByEveryFrom() {
        rewriteRun(
          docker(
            """
              ARG V="3.8"
              FROM python:${V} AS build
              FROM python:$V-slim
              """,
            """
              ARG V="3.9"
              FROM python:${V} AS build
              FROM python:$V-slim
              """
          )
        );
    }

    @Test
    void defaultThatIsTheWholeImage() {
        rewriteRun(
          docker(
            """
              ARG BASE=python:3.8
              ARG PINNED=python:3.8
              FROM ${BASE} AS build
              FROM ${PINNED}@sha256:abc
              """,
            """
              ARG BASE=python:3.9
              ARG PINNED=python:3.9
              FROM ${BASE} AS build
              FROM ${PINNED}
              """
          )
        );
    }

    @Test
    void lastDeclarationOfTheArgument() {
        rewriteRun(
          docker(
            """
              ARG V=3.7
              ARG V=3.8
              FROM python:${V}
              """,
            """
              ARG V=3.7
              ARG V=3.9
              FROM python:${V}
              """
          )
        );
    }

    @Test
    void variableStaysWhenOnlyTheTextAfterItChanges() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              ARG REGISTRY=example.com
              FROM python:${V}-buster
              FROM ${REGISTRY}/openjdk:11
              """,
            """
              ARG V=3.8
              ARG REGISTRY=example.com
              FROM python:${V}-bookworm
              FROM ${REGISTRY}/eclipse-temurin:11
              """
          )
        );
    }

    @Test
    void textIsAddedAfterTheVariable() {
        rewriteRun(
          docker(
            """
              ARG V=3.2
              ARG BASE=node
              FROM ruby:${V}
              FROM ${BASE}
              """,
            """
              ARG V=3.2
              ARG BASE=node
              FROM ruby:${V}-dev
              FROM ${BASE}:22
              """
          )
        );
    }

    @Test
    void fromChangesWhenAnotherOneNeedsTheOldDefault() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              FROM python:${V}
              FROM other:${V}
              """,
            """
              ARG V=3.8
              FROM python:3.9
              FROM other:${V}
              """
          )
        );
    }

    @Test
    void fromChangesWhenTheNewDefaultsDiffer() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              FROM python:${V}
              FROM python:${V}-alpine
              """,
            """
              ARG V=3.8
              FROM python:3.9
              FROM python:3.10-alpine
              """
          )
        );
    }

    @Test
    void fromChangesWhenAnotherDefaultReadsTheArgument() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              ARG OTHER=other:${V}
              FROM python:${V}
              FROM ${OTHER}
              """,
            """
              ARG V=3.8
              ARG OTHER=other:${V}
              FROM python:3.9
              FROM ${OTHER}
              """
          )
        );
    }

    @Test
    void fromChangesWhenTheDefaultHasAVariableItself() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              ARG BASE=python:${V}
              FROM ${BASE}
              """,
            """
              ARG V=3.8
              ARG BASE=python:${V}
              FROM python:3.9
              """
          )
        );
    }

    @Test
    void fromChangesWhenItHasTheDefault() {
        rewriteRun(
          docker(
            "FROM python:${V:-3.8}",
            "FROM python:3.9"
          )
        );
    }

    @Test
    void quotedFrom() {
        rewriteRun(
          docker(
            """
              ARG V=3.8
              FROM "python:${V}" AS build
              """,
            """
              ARG V=3.9
              FROM "python:${V}" AS build
              """
          )
        );
    }
}
