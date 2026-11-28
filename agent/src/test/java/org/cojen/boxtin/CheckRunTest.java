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

package org.cojen.boxtin;

import java.util.ArrayList;
import java.util.List;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;

import org.junit.*;
import static org.junit.Assert.*;

public class CheckRunTest {
    public static void main(String[] args) throws Exception {
        org.junit.runner.JUnitCore.main(CheckRunTest.class.getName());
    }

    @Test
    public void fail() throws Exception {
        // Cannot work when not actually called from a run method.
        try {
            SecurityAgent.checkRun(Thread.currentThread(), getClass());
            fail();
        } catch (SecurityException e) {
            // Expected.
        }
    }

    @Test
    public void base() throws Exception {
        var t = new Base();

        t.run();
        assertEquals(List.of("ran"), t.results);

        t.start();
        t.join();
        assertEquals(List.of("ran", "ran"), t.results);

        t.run();
        assertEquals(List.of("ran", "ran", "ran"), t.results);
    }

    static class Base extends Thread {
        final ArrayList<Object> results = new ArrayList<>();

        @Override
        public void run() {
            try {
                SecurityAgent.checkRun(this, Base.class);
            } catch (SecurityException e) {
                results.add(e);
                return;
            }

            doRun();
        }

        void doRun() {
            results.add("ran");
        }
    }

    @Test
    public void derived() throws Exception {
        var t = new Derived();
        t.start();
        t.join();
        assertEquals(List.of("ran"), t.results);
    }

    static class Derived extends Base {
        @Override
        public void run() {
            super.run();
        }
    }

    @Test
    public void twice() throws Exception {
        var t = new Twice();
        t.start();
        t.join();
        assertEquals(List.of("ran", "ran"), t.results);
    }

    static class Twice extends Base {
        @Override
        public void run() {
            super.run();
            super.run();
        }
    }

    @Test
    public void reenter() throws Exception {
        var t = new Reenter();
        t.start();
        t.join();
        assertEquals(1, t.results.size());
        assertTrue(t.results.get(0) instanceof SecurityException);
    }

    static class Reenter extends Base {
        @Override
        void doRun() {
            run();
        }
    }

    @Test
    public void threadPool() throws Exception {
        ExecutorService exec = Executors.newCachedThreadPool();
        var t = new ViaExecutor(exec);
        t.start();
        t.join();
        assertEquals(1, t.results.size());
        assertTrue(t.results.get(0) instanceof SecurityException);
        exec.shutdown();
    }

    @Test
    public void forkJoinPool() throws Exception {
        var t = new ViaExecutor(ForkJoinPool.commonPool());
        t.start();
        t.join();
        assertEquals(1, t.results.size());
        assertTrue(t.results.get(0) instanceof SecurityException);
    }

    static class ViaExecutor extends Base {
        private final ExecutorService mExec;

        ViaExecutor(ExecutorService exec) {
            mExec = exec;
        }

        @Override
        void doRun() {
            try {
                mExec.submit(this).get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException r) {
                    throw r;
                }
                throw new RuntimeException(cause);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
