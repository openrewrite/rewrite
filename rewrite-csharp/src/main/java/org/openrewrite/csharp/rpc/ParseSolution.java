/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.csharp.rpc;

import lombok.Value;
import org.openrewrite.rpc.request.RpcRequest;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * RPC request to parse a .sln or .csproj via MSBuildWorkspace.
 * The C# side loads the solution/project, resolves references,
 * and parses all source files with correct type attribution.
 */
@Value
class ParseSolution implements RpcRequest {
    /**
     * Path to the .sln or .csproj file to parse.
     */
    Path path;

    /**
     * Repository root directory for computing relative source paths.
     */
    Path rootDir;

    /**
     * Options to pass to the C# side, such as whether to require print-equals-input validation.
     */
    Map<String, Object> options;

    /**
     * Whether the response holds the project files alone, and each source file follows from
     * {@link ParseSolutionNext}, parsed as it is asked for. A server that predates it answers with every file.
     */
    boolean stream;

    /**
     * The project files another parse of the same repository already emitted, as that of a solution that shares
     * projects with this one. The C# side leaves them and their source files out, and does not load a solution
     * that declares no other project. A server that predates it emits them again.
     */
    List<Path> parsedProjects;
}
