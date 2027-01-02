/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import {unifiedDiff} from "../diff";
import {MarkersKind, MarkupWarn} from "../markers";
import {MarkerPrinter, PrintOutputCapture, TreePrinters} from "../print";
import {SourceFile} from "../tree";
import {dedent} from "../util";
import {SourceSpec} from "./rewrite-test";

/**
 * Expects the recipe to keep the text of `spec` and only put warnings in front of it, one containing each of
 * the given messages, in order.
 *
 * @example
 * unchangedWithWarning(packageJson(PACKAGE_JSON), "npm rejects this edit (ERESOLVE)")
 */
export function unchangedWithWarning<T extends SourceFile>(spec: SourceSpec<T>, message: string,
                                                           ...furtherMessages: string[]): SourceSpec<T> {
    if (spec.before === null || spec.after !== undefined) {
        throw new Error("unchangedWithWarning needs a spec with a before and no after, since it expects the text to stay as it is.");
    }
    const before = dedent(spec.before);
    const messages = [message, ...furtherMessages];
    return {
        ...spec,
        // Accepts any text here, because afterRecipe can tell the warnings from the text by their markers
        after: actual => actual,
        afterRecipe: async (sourceFile: T) => {
            await expectOnlyWarnings(sourceFile, before, messages);
            await spec.afterRecipe?.(sourceFile);
        }
    };
}

async function expectOnlyWarnings(sourceFile: SourceFile, before: string, messages: string[]): Promise<void> {
    const warnings = sourceFile.markers.markers.filter((m): m is MarkupWarn => m.kind === MarkersKind.MarkupWarn);
    const problems: string[] = [];
    if (warnings.length !== messages.length || !warnings.every((w, i) => w.message.includes(messages[i]))) {
        problems.push(warnings.length === 0 ? "The recipe put no warning in front of it." :
            `The recipe put ${pluralWarnings(warnings.length)} in front of it:\n  ${warnings.map(w => w.message).join("\n  ")}`);
    }

    const text = await TreePrinters.print(sourceFile, new PrintOutputCapture({
        ...MarkerPrinter.DEFAULT,
        beforeSyntax: (marker, cursor, commentWrapper) => warnings.some(w => w.id === marker.id) ? "" :
            MarkerPrinter.DEFAULT.beforeSyntax(marker, cursor, commentWrapper)
    }));
    if (text !== before) {
        const path = sourceFile.sourcePath;
        problems.push(`The recipe changed the text:\n${unifiedDiff({path, text: before}, {path, text})}`);
    }

    if (problems.length > 0) {
        throw new Error([
            `Expected ${sourceFile.sourcePath} to keep its text and get ${pluralWarnings(messages.length)} ` +
            `in front of it, containing:\n  ${messages.join("\n  ")}`,
            ...problems
        ].join("\n"));
    }
}

function pluralWarnings(count: number): string {
    return `${count} warning${count === 1 ? "" : "s"}`;
}
