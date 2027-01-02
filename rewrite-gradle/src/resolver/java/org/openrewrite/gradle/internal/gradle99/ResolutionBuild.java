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
package org.openrewrite.gradle.internal.gradle99;

import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.internal.BuildDefinition;
import org.gradle.api.internal.GradleInternal;
import org.gradle.api.internal.StartParameterInternal;
import org.gradle.api.internal.initialization.ClassLoaderScope;
import org.gradle.api.internal.project.ProjectIdentity;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.api.internal.project.ProjectState;
import org.gradle.api.internal.project.ProjectStateRegistry;
import org.gradle.api.internal.properties.GradlePropertiesController;
import org.gradle.api.logging.configuration.WarningMode;
import org.gradle.initialization.BuildRequestMetaData;
import org.gradle.initialization.DefaultBuildCancellationToken;
import org.gradle.initialization.DefaultBuildRequestMetaData;
import org.gradle.initialization.NoOpBuildEventConsumer;
import org.gradle.internal.Pair;
import org.gradle.internal.build.AbstractBuildState;
import org.gradle.internal.build.BuildState;
import org.gradle.internal.build.BuildStateRegistry;
import org.gradle.internal.build.RootBuildState;
import org.gradle.internal.buildoption.InternalOptions;
import org.gradle.internal.buildprocess.BuildProcessScopeServices;
import org.gradle.internal.buildtree.BuildModelParameters;
import org.gradle.internal.buildtree.BuildModelParametersFactory;
import org.gradle.internal.buildtree.BuildTreeLifecycleController;
import org.gradle.internal.buildtree.BuildTreeServices;
import org.gradle.internal.buildtree.BuildTreeState;
import org.gradle.internal.buildtree.RunTasksRequirements;
import org.gradle.internal.classpath.ClassPath;
import org.gradle.internal.code.UserCodeApplicationContext;
import org.gradle.internal.composite.IncludedBuildInternal;
import org.gradle.internal.concurrent.CompositeStoppable;
import org.gradle.internal.concurrent.Stoppable;
import org.gradle.internal.deprecation.DeprecationLogger;
import org.gradle.internal.id.UniqueId;
import org.gradle.internal.logging.services.LoggingServiceRegistry;
import org.gradle.internal.nativeintegration.services.NativeServices;
import org.gradle.internal.problems.NoOpProblemDiagnosticsFactory;
import org.gradle.internal.resources.DefaultResourceLockCoordinationService;
import org.gradle.internal.resources.ResourceLockCoordinationService;
import org.gradle.internal.scopeids.id.BuildInvocationScopeId;
import org.gradle.internal.service.CloseableServiceRegistry;
import org.gradle.internal.service.ServiceRegistry;
import org.gradle.internal.service.ServiceRegistryBuilder;
import org.gradle.internal.service.scopes.GradleUserHomeScopeServiceRegistry;
import org.gradle.internal.session.BuildSessionState;
import org.gradle.internal.session.CrossBuildSessionState;
import org.gradle.internal.time.Time;
import org.gradle.internal.work.ProjectParallelExecutionController;
import org.gradle.internal.work.WorkerLeaseRegistry;
import org.gradle.internal.work.WorkerLeaseService;
import org.gradle.testfixtures.internal.ProjectBuilderProjectDescriptor;
import org.gradle.testfixtures.internal.TestGlobalScopeServices;
import org.gradle.util.Path;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * A Gradle build with projects but no settings or build scripts, set up as Gradle's {@code ProjectBuilder} sets one
 * up. It leaves out the check that the JVM can run a Gradle daemon, and the classes {@code ProjectBuilder} injects into
 * the system class loader, which Java 9 and later only allow with {@code --add-opens}.
 */
final class ResolutionBuild implements AutoCloseable {

    private static @Nullable ServiceRegistry globalServices;

    private final CompositeStoppable stoppable = CompositeStoppable.stoppable();
    private final ProjectInternal rootProject;

    /**
     * @param gradleUserHome Gradle's caches of downloaded metadata. Gradle stops an idle user home's services when a build
     *                       uses another.
     */
    ResolutionBuild(String rootProjectName, File projectDir, File gradleUserHome, List<String> updateLocks) {
        StartParameterInternal startParameter = new StartParameterInternal();
        startParameter.setGradleUserHomeDir(gradleUserHome);
        startParameter.setCurrentDir(projectDir);
        startParameter.doNotSearchUpwards();
        if (!updateLocks.isEmpty()) {
            startParameter.setLockedDependenciesToUpdate(updateLocks);
        }
        ServiceRegistry global = globalServices(gradleUserHome);

        BuildRequestMetaData requestMetaData = new DefaultBuildRequestMetaData(Time.currentTimeMillis());
        CrossBuildSessionState crossBuildSession = new CrossBuildSessionState(global, startParameter, projectDir);
        BuildSessionState buildSession = new BuildSessionState(global.get(GradleUserHomeScopeServiceRegistry.class), crossBuildSession,
                startParameter, requestMetaData, ClassPath.EMPTY, new DefaultBuildCancellationToken(), requestMetaData.getClient(),
                new NoOpBuildEventConsumer());
        RunTasksRequirements requirements = new RunTasksRequirements(startParameter);
        InternalOptions internalOptions = crossBuildSession.getServices().get(InternalOptions.class);
        // Plugins may only be applied while Gradle tracks which code applies them
        UserCodeApplicationContext userCode = crossBuildSession.getServices().get(UserCodeApplicationContext.class);
        userCode.startTrackingApplications();
        BuildModelParameters modelParameters = buildSession.getServices().get(BuildModelParametersFactory.class)
                .parametersForRootBuildTree(requirements, internalOptions);
        BuildTreeState buildTree = new BuildTreeState(buildSession.getServices(), requirements, modelParameters,
                new BuildInvocationScopeId(UniqueId.generate()));
        RootBuild build = new RootBuild(projectDir, startParameter, buildTree.getServices().get(BuildTreeServices.class));
        CloseableServiceRegistry buildServices = build.getBuildServices();
        buildServices.get(BuildStateRegistry.class).attachRootBuild(build);
        DeprecationLogger.init(WarningMode.None, null, null, NoOpProblemDiagnosticsFactory.EMPTY_STREAM);

        WorkerLeaseService workerLeases = buildServices.get(WorkerLeaseService.class);
        WorkerLeaseRegistry.WorkerLeaseCompletion workerLease = workerLeases.maybeStartWorker();
        buildServices.get(ProjectParallelExecutionController.class).startProjectExecution(false);
        GradleInternal gradle = build.getMutableModel();
        gradle.setIncludedBuilds(Collections.emptyList());
        buildServices.get(GradlePropertiesController.class).loadGradleProperties(build.getBuildIdentity(), build.getBuildRootDir(), false);

        ClassLoaderScope baseScope = gradle.getClassLoaderScope();
        ProjectIdentity identity = ProjectIdentity.forRootProject(build.getIdentityPath(), rootProjectName);
        ProjectState state = buildServices.get(ProjectStateRegistry.class)
                .registerProject(build, new ProjectBuilderProjectDescriptor(identity, projectDir, new File(projectDir, "build.gradle"), null));
        state.createMutableModel(baseScope.createChild("root-project", null), baseScope);
        rootProject = state.getMutableModel();
        gradle.setDefaultProjectState(state);
        buildServices.get(ResourceLockCoordinationService.class)
                .withStateLock(DefaultResourceLockCoordinationService.lock(rootProject.getOwner().getAccessLock()));

        stoppable.add((Stoppable) workerLeases::runAsIsolatedTask, (Stoppable) workerLease::leaseFinish, buildServices, buildTree,
                (Stoppable) userCode::stopTrackingApplications, buildSession, crossBuildSession);
    }

    ProjectInternal getRootProject() {
        return rootProject;
    }

    ProjectInternal childProject(ProjectInternal parent, String name, File projectDir) {
        ProjectIdentity parentIdentity = parent.getProjectIdentity();
        ProjectIdentity identity = ProjectIdentity.forSubproject(parentIdentity.getBuildPath(), parentIdentity.getProjectPath().child(name));
        ProjectBuilderProjectDescriptor descriptor = new ProjectBuilderProjectDescriptor(identity, projectDir, new File(projectDir, "build.gradle"), parentIdentity);
        ((ProjectBuilderProjectDescriptor) parent.getOwner().getDescriptor()).addChild(descriptor.getIdentity());
        ProjectState state = parent.getServices().get(ProjectStateRegistry.class).registerProject(parent.getServices().get(BuildState.class), descriptor);
        state.createMutableModel(parent.getClassLoaderScope().createChild("project-" + name, null), parent.getBaseClassLoaderScope());
        ProjectInternal project = state.getMutableModel();
        project.getServices().get(ResourceLockCoordinationService.class)
                .withStateLock(DefaultResourceLockCoordinationService.lock(project.getOwner().getAccessLock()));
        return project;
    }

    @Override
    public void close() {
        stoppable.stop();
    }

    private static synchronized ServiceRegistry globalServices(File gradleUserHome) {
        if (globalServices == null) {
            NativeServices.initializeOnDaemon(gradleUserHome, NativeServices.NativeServicesMode.DISABLED);
            globalServices = ServiceRegistryBuilder.builder()
                    .displayName("rewrite Gradle resolution services")
                    .parent(LoggingServiceRegistry.newNestedLogging())
                    .parent(NativeServices.getInstance())
                    // Caches in memory, and a module registry that needs no Gradle installation
                    .provider(new TestGlobalScopeServices())
                    .provider(new BuildProcessScopeServices())
                    .build();
        }
        return globalServices;
    }

    private static class RootBuild extends AbstractBuildState implements RootBuildState {
        RootBuild(File rootProjectDir, StartParameterInternal startParameter, BuildTreeServices buildTreeServices) {
            super(buildTreeServices, BuildDefinition.fromStartParameter(startParameter, rootProjectDir, null), Path.ROOT, null);
        }

        @Override
        public CloseableServiceRegistry getBuildServices() {
            return super.getBuildServices();
        }

        @Override
        public void ensureProjectsLoaded() {
        }

        @Override
        public void ensureProjectsConfigured() {
        }

        @Override
        public boolean isImplicitBuild() {
            return false;
        }

        @Override
        public StartParameterInternal getStartParameter() {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T run(Function<? super BuildTreeLifecycleController, T> action) {
            throw new UnsupportedOperationException();
        }

        @Override
        public IncludedBuildInternal getModel() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<Pair<ModuleVersionIdentifier, ProjectComponentIdentifier>> getAvailableModules() {
            throw new UnsupportedOperationException();
        }
    }
}
