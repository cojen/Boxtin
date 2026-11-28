/*
 *  Copyright 2026 Cojen.org
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.cojen.boxtin.tests;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.*;
import static org.junit.Assert.*;

/**
 * Attempting to call run on a thread managed by a thread pool should be denied.
 *
 * @author Brian S. O'Neill
 */
public class ThreadDoubleStartTest {
    public static void main(String[] args) throws Exception {
        org.junit.runner.JUnitCore.main(ThreadDoubleStartTest.class.getName());
    }

    @Test
    public void threadPool() throws Exception {
        threadPool(Executors.newCachedThreadPool());
    }

    @Test
    public void forkJoinPool() throws Exception {
        threadPool(ForkJoinPool.commonPool());
    }

    private void threadPool(ExecutorService exec) throws Exception {
        try {
            exec.submit(() -> {
                Thread.currentThread().run();
            }).get();

            fail();
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof SecurityException);
        }

        try {
            exec.submit(Thread.currentThread()).get();

            fail();
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof SecurityException);
        }

        try {
            var exRef = new AtomicReference<Throwable>();

            exec.submit(() -> {
                var thread = new Thread(Thread.currentThread());

                thread.setUncaughtExceptionHandler((t, e) -> {
                    exRef.set(e);
                });

                thread.start();

                try {
                    thread.join();
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }).get();

            assertTrue(exRef.get() instanceof SecurityException);
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof SecurityException);
        }

        exec.shutdown();
    }
}
