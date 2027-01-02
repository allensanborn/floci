package io.floci.aws.lifecycle;

import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testing.DockerApiRecorder;
import io.quarkus.arc.Arc;
import io.quarkus.runtime.Application;
import io.quarkus.runtime.Quarkus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.main.LaunchResult;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import io.quarkus.test.junit.main.QuarkusMainTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

/**
 * With every container-backed service switched off, no service calls Docker at shutdown either: the
 * teardown that runs when Floci stops lists and removes nothing on the daemon. The test starts Floci,
 * stops it once it has started, and looks at the Docker calls made from then on.
 */
@QuarkusMainTest
@QuarkusTestResource(value = ContainerServicesOffShutdownIntegrationTest.StopOnceStartedResource.class,
        restrictToAnnotatedClass = true)
class ContainerServicesOffShutdownIntegrationTest {

    /**
     * {@link ContainerServicesOffResource}, which also stops Floci as soon as it has started and
     * injects the Docker calls made since into the test's {@code Supplier<List<String>>} field. The
     * test runs in another class loader than Floci and this resource, so it gets them as JDK types.
     */
    public static class StopOnceStartedResource extends ContainerServicesOffResource {

        private volatile int startedCalls = -1;
        private volatile Optional<String> ownContainerId = Optional.empty();
        private Thread stopper;

        @Override
        public Map<String, String> start() {
            Map<String, String> overrides = super.start();
            stopper = Thread.ofVirtual().name("stop-once-started").start(this::stopOnceStarted);
            return overrides;
        }

        @Override
        public void inject(TestInjector testInjector) {
            testInjector.injectIntoFields((Supplier<List<String>>) this::shutdownCalls,
                    new TestInjector.MatchesType(Supplier.class));
        }

        @Override
        public void stop() {
            stopper.interrupt();
            super.stop();
        }

        private void stopOnceStarted() {
            try {
                while (Application.currentApplication() == null || !Application.currentApplication().isStarted()) {
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            ownContainerId = Arc.container().instance(CurrentContainerNetworkResolver.class).get()
                    .resolveContainerId();
            startedCalls = recorder().requests().size();
            Quarkus.asyncExit(0);
        }

        /** The calls made for a service since Floci started. */
        private List<String> shutdownCalls() {
            if (startedCalls < 0) {
                return List.of("(Floci stopped before it had started)");
            }
            List<String> requests = recorder().requests();
            return DockerApiRecorder.serviceCalls(requests.subList(startedCalls, requests.size()), ownContainerId);
        }
    }

    Supplier<List<String>> shutdownCalls;

    @Test
    void shutdownMakesNoDockerCallWhenEveryContainerServiceIsOff(QuarkusMainLauncher launcher) {
        LaunchResult result = launcher.launch();

        assertThat(result.getErrorOutput(), result.exitCode(), is(0));
        assertThat(shutdownCalls.get(), empty());
    }
}
