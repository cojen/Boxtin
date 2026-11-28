/*
 *  Copyright 2025 Cojen.org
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

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

import java.security.ProtectionDomain;

import java.util.EnumSet;
import java.util.Iterator;
import java.util.Map;

import java.util.concurrent.ForkJoinWorkerThread;

/**
 * The {@code SecurityAgent} is an instrumentation agent which transforms classes such that
 * access checks are enforced. As a result of these transformations, calling a denied operation
 * throws a {@link SecurityException}, or it can perform a specific {@link DenyAction action}.
 *
 * <p>The agent can be launched with a custom {@link Controller} as follows:
 *
 * <pre>
 * java -javaagent:Boxtin.jar=my.app.SecurityController ...
 * </pre>
 * 
 * <p>If the controller is specified as "default", then a default one is selected which only
 * allows limited access to the {@link RulesApplier#java_base java.base} module.
 *
 * <p>The controller must have a public constructor which has no arguments, or it must have a
 * public constructor which accepts a single {@code String} argument. To supply a string value,
 * append it after the controller name:
 *
 * <pre>
 * java -javaagent:Boxtin.jar=my.app.SecurityController=custom.value ...
 * </pre>
 *
 * <p>If no controller is specified, then the {@link #activate activate} method must be
 * called later, preferably from the main method.
 *
 * @author Brian S. O'Neill
 */
public final class SecurityAgent {
    /* 
       Note: Some of the public methods in this class are documented as hidden, but there's no
       expectation that this offers any security. The intent is to keep the documentation clean.
       For the most part, calling these methods is harmless, and the ClassFileTransformer
       explicitly denies access to them anyhow.
     */

    static final boolean DEBUG = Boolean.getBoolean(SecurityAgent.class.getName() + ".DEBUG");

    private static final Object LOCK = new Object();

    private static final ClassLoader ALT_LOADER;

    private static Instrumentation cInst;

    private static volatile SecurityAgent cAgent;

    static {
        if (SecurityAgent.class.getClassLoader() == null) {
            ALT_LOADER = ClassLoader.getSystemClassLoader();
        } else {
            ALT_LOADER = null;
        }
    }

    /**
     * The premain method should only be called by the instrumentation layer, when the JVM
     * starts.
     *
     * @hidden
     */
    public static void premain(String agentArgs, Instrumentation inst) {
        synchronized (LOCK) {
            if (cInst != null) {
                // Already called.
                throw new SecurityException();
            }
            if (inst == null) {
                throw new NullPointerException();
            }
            cInst = inst;
        }

        Controller controller = initController(agentArgs);

        if (controller != null) {
            activate(controller);
        }
    }

    static Controller initController(String agentArgs) {
        if (agentArgs == null || agentArgs.isEmpty()) {
            return null;
        }

        if ("default".equals(agentArgs)) {
            return new DefaultController();
        }

        String controllerName, controllerArgs;

        int ix = agentArgs.indexOf('=');

        if (ix < 0) {
            controllerName = agentArgs;
            controllerArgs = null;
        } else {
            controllerName = agentArgs.substring(0, ix);
            controllerArgs = agentArgs.substring(ix + 1);
        }

        Class<?> controllerClass;

        try {
            controllerClass = ClassLoader.getSystemClassLoader().loadClass(controllerName);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Controller class isn't found: " + controllerName);
        }

        if (!Controller.class.isAssignableFrom(controllerClass)) {
            throw new IllegalArgumentException
                ("Controller class doesn't implement the Controller interface: " + controllerName);
        }

        Constructor<?> ctor1, ctor2;

        try {
            ctor1 = controllerClass.getConstructor();
        } catch (NoSuchMethodException e) {
            ctor1 = null;
        }

        try {
            ctor2 = controllerClass.getConstructor(String.class);
        } catch (NoSuchMethodException e2) {
            ctor2 = null;
        }

        if (ctor1 == null && ctor2 == null) {
            throw new IllegalArgumentException
                ("Controller class doesn't have an appropriate public constructor: " +
                 controllerName);
        }

        try {
            if (ctor1 != null && (ctor2 == null || controllerArgs == null)) {
                return (Controller) ctor1.newInstance();
            } else {
                return (Controller) ctor2.newInstance(controllerArgs);
            }
        } catch (Exception e) {
            Throwable cause = e;
            if (e instanceof InvocationTargetException) {
                cause = e.getCause();
            }
            throw new IllegalArgumentException
                ("Unable to construct the Controller: " + controllerName, cause);
        }
    }

    /**
     * Activate the security agent if not already done so. Activation should be done as early
     * as possible, because some classes which have already been loaded might not be
     * transformable.
     *
     * @param controller if null, a default one is used which only allows limited access to the
     * {@link RulesApplier#java_base java.base} module
     * @throws IllegalStateException if the {@code SecurityAgent} wasn't loaded
     * @throws SecurityException if already activated
     */
    public static void activate(Controller controller) {
        if (controller == null) {
            controller = new DefaultController();
        }

        Instrumentation inst;
        SecurityAgent agent;

        synchronized (LOCK) {
            if ((inst = cInst) == null) {
                throw new IllegalStateException("SecurityAgent must be loaded using -javaagent");
            }
            if (cAgent != null) {
                // Already activated.
                throw new SecurityException();
            }
            cAgent = agent = new SecurityAgent(controller);
        }

        inst.addTransformer(agent.new Transformer(), false);

        var redefiner = new Redefiner();
        inst.addTransformer(redefiner, true);

        try {
            // Transform a few JDK classes. See Redefiner.transform.
            inst.retransformClasses(MethodHandles.Lookup.class,
                                    Thread.class, ForkJoinWorkerThread.class);
        } catch (UnmodifiableClassException e) {
            logException(e);
        }

        inst.removeTransformer(redefiner);
    }

    /**
     * Should only be used by the tests. Pass null to deactivate.
     */
    static SecurityAgent testActivate(Controller controller) {
        return cAgent = controller == null ? null : new SecurityAgent(controller);
    }

    /**
     * Returns true if a call to {@link #activate activate} succeeded. Once activated, the
     * security agent cannot be deactivated.
     */
    public static boolean isActivated() {
        return cAgent != null;
    }

    static void logException(Throwable ex) {
        String message = ex.getMessage();
        if (message == null) {
            message = ex.toString();
        }
        logException(message, ex);
    }

    static void logException(String message, Throwable ex) {
        log(System.Logger.Level.ERROR, message, ex);
    }

    private static void log(System.Logger.Level level, String message, Throwable ex) {
        try {
            System.getLogger(SecurityAgent.class.getName()).log(level, message, ex);
        } catch (Throwable e) {
            // Last resort.
            synchronized (System.err) {
                e.printStackTrace(System.err);
                if (message != null) {
                    System.err.println(message);
                }
                if (ex != null) {
                    ex.printStackTrace(System.err);
                }
            }
        }
    }

    private final Controller mController;

    private SecurityAgent(Controller controller) {
        mController = controller;
    }

    private static class Redefiner implements ClassFileTransformer {
        @Override
        public byte[] transform(Module module,
                                ClassLoader loader,
                                String className,
                                Class<?> classBeingRedefined,
                                ProtectionDomain protectionDomain,
                                byte[] classBuffer)
        {
            try {
                if ("java/lang/invoke/MethodHandles$Lookup".equals(className)) {
                    // Hidden classes aren't passed to ClassFileTransformers. As a workaround,
                    // redefine the defineHiddenClass methods to directly call into the
                    // SecurityAgent, which can then transform it.
                    return ClassFileProcessor.begin(classBuffer).transformHiddenClassCreation();
                }

                if ("java/lang/Thread".equals(className) ||
                    "java/util/concurrent/ForkJoinWorkerThread".equals(className))
                {
                    // Insert a call to checkRun, to prevent calling run on a running thread.
                    // This only detects problems when using the standard thread pools. Custom
                    // thread pools won't be checked, and so they'll need an explicit check.
                    return ClassFileProcessor.begin(classBuffer).transformThreadRun();
                }
            } catch (Throwable ex) {
                return transformFailure(ex, className, classBuffer);
            }

            return null;
        }
    }

    private class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(Module module,
                                ClassLoader loader,
                                String className,
                                Class<?> classBeingRedefined,
                                ProtectionDomain protectionDomain,
                                byte[] classBuffer)
        {
            if (classBeingRedefined != null) {
                return null;
            }

            return SecurityAgent.this.transform(module, className, classBuffer);
        }
    }

    // Is package-private for testing.
    byte[] transform(Module module, String className, byte[] classBuffer) {
        try {
            if (module.getClassLoader() == null) {
                // Classes loaded by the bootstrap class loader are allowed to call anything.
                return null;
            }

            Rules rules = mController.rulesForCaller(module);

            return rules == null ? null
                : ClassFileProcessor.begin(classBuffer).transform(module, rules);
        } catch (Throwable ex) {
            return transformFailure(ex, className, classBuffer);
        }
    }

    private static byte[] transformFailure(Throwable ex, String className, byte[] classBuffer) {
        if (ex instanceof ClassFormatException cfe && cfe.ignore) {
            return classBuffer;
        }

        logException("Failed to transform class: " + className, ex);

        // Any exception thrown from this method is discarded, and the class won't be
        // transformed. Instead, return a fake class to be fail-secure.

        try {
            return EmptyClassMaker.make(className);
        } catch (Throwable e2) {
            // Everything is broken.
            try {
                logException(e2);
            } finally {
                Runtime.getRuntime().halt(1);
            }
            throw e2;
        }
    }

    /**
     * Is called by a reflection access method. Module comparison should be performed as a
     * prerequisite. True is returned if the corresponding rule set allows access.
     *
     * @param caller the class which is calling the target
     * @param target the class which has an operation which is potentially denied for the caller
     * @param name target method name, or null/"<init>" if a constructor
     * @param desc partial descriptor for target method or constructor
     */
    static boolean isAllowed(Class<?> caller, Class<?> target, String name, String desc) {
        return Proxy.isAllowed(caller, target, name, desc);
    }

    /**
     * Is called by a reflection access method. Module comparison should be performed as a
     * prerequisite. True is returned if the corresponding rule set allows access.
     *
     * @param caller the class which is calling the target
     * @param target the class which has an operation which is potentially denied for the caller
     */
    static boolean isAnyDenied(Class<?> caller, Class<?> target) {
        return !Proxy.isAllowed(caller, target, null, null);
    }

    /**
     * Note: Must be public because it needs to be accessed from the MethodHandles.Lookup class.
     *
     * @hidden
     */
    public static byte[] transformHiddenClass(MethodHandles.Lookup lookup, byte[] classBuffer) {
        return Proxy.transformHiddenClass(lookup, classBuffer);
    }

    /**
     * Is called by a modified Thread.run method.
     *
     * Note: Must be public because it needs to be accessed from the Thread class.
     *
     * @hidden
     * @throws SecurityException if the run method cannot be called because the thread is running
     */
    public static void checkRun(Thread thread, Class<?> caller) {
        Thread.State state = thread.getState();

        if (state == Thread.State.NEW || state == Thread.State.TERMINATED || thread.isVirtual()) {
            // Allowed.
            return;
        }

        StackWalker walker = StackWalker.getInstance
            (EnumSet.of(StackWalker.Option.RETAIN_CLASS_REFERENCE,
                        StackWalker.Option.SHOW_HIDDEN_FRAMES), 4);

        boolean result = walker.walk(s -> {
            Iterator<StackWalker.StackFrame> it = s.iterator();

            StackWalker.StackFrame frame;

            do {
                frame = it.next();
            } while (it.hasNext() &&
                     (!frame.getMethodName().equals("run") || frame.getDeclaringClass() != caller));

            Class<?> prev = caller;

            // Every frame below must be a run call of the thread's own class chain.
            while (it.hasNext()) {
                frame = it.next();
                Class<?> c = frame.getDeclaringClass();
                if (!frame.getMethodName().equals("run") ||
                    c == prev || !prev.isAssignableFrom(c) ||
                    !c.isAssignableFrom(thread.getClass()))
                {
                    return false;
                }
                prev = c;
            }

            try {
                // Bottom frame must be the thread's own entry.
                return prev == thread.getClass().getMethod("run").getDeclaringClass();
            } catch (NoSuchMethodException e) {
                return false;
            }
        });

        if (!result) {
            throw new SecurityException();
        }
    }

    /**
     * Note: Must be public because it needs to be accessed from transformed classes, but
     * access to this method is explicitly denied by ClassFileProcessor before transformation.
     *
     * @hidden
     */
    public static Caller callerFor(Class<?> caller) {
        return new Caller(caller);
    }

    /**
     * The agent should be loaded by the bootstrap ClassLoader, as specified by the
     * Boot-Class-Path option in the MANIFEST.MF file. The jar file can also be specified on
     * the module path, in which case it will ALSO be loaded by the system ClassLoader. All the
     * magic stuff going on in the static initializer of this class is intended to find the real
     * SecurityAgent instance, which should be invoked by the isAllowed method.
     */
    private static class Proxy {
        private static final MethodHandle IS_ALLOWED_H, TRANSFORM_H;

        static {
            var lookup = MethodHandles.lookup();

            var mt1 = MethodType.methodType
                (boolean.class, Class.class, Class.class, String.class, String.class);
            var mt2 = MethodType.methodType
                (byte[].class, MethodHandles.Lookup.class, byte[].class);

            MethodHandle mh1, mh2;

            try {
                Object agent = agent();

                if (agent != null) {
                    mh1 = lookup.findVirtual(SecurityAgent.class, "isAllowed2", mt1);
                    mh2 = lookup.findVirtual(SecurityAgent.class, "transformHiddenClass2", mt2);
                } else {
                    try {
                        Class<?> altClass = Class.forName
                            (SecurityAgent.class.getName(), false, SecurityAgent.ALT_LOADER);

                        lookup = lookup.in(altClass);

                        agent = lookup.findStatic
                            (altClass, "agent", MethodType.methodType(altClass))
                            .invoke();

                        if (agent != null) {
                            mh1 = lookup.findVirtual(altClass, "isAllowed2", mt1);
                            mh2 = lookup.findVirtual(altClass, "transformHiddenClass2", mt2);
                        } else {
                            mh1 = lookup.findStatic(altClass, "isAllowed3", mt1);
                            mh2 = lookup.findStatic(altClass, "transformHiddenClass3", mt2);
                        }
                    } catch (ClassNotFoundException e) {
                        agent = null;
                        mh1 = lookup.findStatic(SecurityAgent.class, "isAllowed3", mt1);
                        mh2 = lookup.findStatic(SecurityAgent.class, "transformHiddenClass3", mt2);
                    }
                }

                if (agent != null) {
                    mh1 = MethodHandles.insertArguments(mh1, 0, agent);
                    mh2 = MethodHandles.insertArguments(mh2, 0, agent);
                }
            } catch (ExceptionInInitializerError e) {
                throw e;
            } catch (Throwable e) {
                throw new ExceptionInInitializerError(e);
            }

            IS_ALLOWED_H = mh1;
            TRANSFORM_H = mh2;
        }

        /**
         * Note: Pass null for name and desc to check if all operations are allowed.
         */
        static boolean isAllowed(Class<?> caller, Class<?> target, String name, String desc) {
            try {
                return (boolean) IS_ALLOWED_H.invokeExact(caller, target, name, desc);
            } catch (SecurityException e) {
                throw e;
            } catch (Throwable e) {
                throw new SecurityException(e);
            }
        }

        static byte[] transformHiddenClass(MethodHandles.Lookup lookup, byte[] classBuffer) {
            try {
                return (byte[]) TRANSFORM_H.invokeExact(lookup, classBuffer);
            } catch (Throwable e) {
                throw new SecurityException(e);
            }
        }
    }

    /**
     * Note: Must be public because it can be accessed from a different ClassLoader.
     *
     * @hidden
     */
    public static SecurityAgent agent() {
        return cAgent;
    }

    /**
     * Note: Must be public because it can be accessed from a different ClassLoader.
     *
     * Note: Module comparison should be performed as a prerequisite.
     *
     * Note: Pass null for name and desc to check if all operations are allowed.
     *
     * @hidden
     */
    public boolean isAllowed2(Class<?> caller, Class<?> target, String name, String desc) {
        // Note: Any changes to this method might need to be reflected in the
        // ClassFileProcessor.ruleForConstructor or ruleForMethod methods.

        if (target.getName().equals(SecurityAgent.class.getName())) {
            return false;
        }

        if (!target.getModule().isNamed()) {
            // Unnamed modules cannot have rules defined.
            return true;
        }

        Module module = caller.getModule();
        Rules rules = mController.rulesForCaller(module);

        if (rules == null) {
            return true;
        }

        Rules.ForClass forClass = rules.forClass(module, target);

        if (name == null && desc == null) {
            return !forClass.isAnyDenied();
        }

        if (name == null || name.equals("<init>")) {
            return forClass.ruleForConstructor(desc).isAllowed();
        }

        if (!forClass.ruleForMethod(name, desc).isAllowed()) {
            return false;
        }

        Map<String, DenyAction> denials = rules.denialsForMethod(name, desc);

        if (!denials.isEmpty()) {
            ClassLoader loader = target.getClassLoader();

            for (String className : denials.keySet()) {
                Class<?> clazz;
                try {
                    clazz = Class.forName(className.replace('/', '.'), false, loader);
                } catch (ClassNotFoundException e) {
                    continue;
                }
                if (clazz.isAssignableFrom(target)) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Note: Module comparison should be performed as a prerequisite.
     *
     * Note: Pass null for name and desc to check if all operations are allowed.
     */
    private static boolean isAllowed3(Class<?> caller, Class<?> target, String name, String desc) {
        SecurityAgent agent = agent();
        return agent != null && agent.isAllowed2(caller, target, name, desc);
    }

    /**
     * Note: Must be public because it can be accessed from a different ClassLoader.
     *
     * @hidden
     */
    public byte[] transformHiddenClass2(MethodHandles.Lookup lookup, byte[] classBuffer) {
        // A copy of the class buffer is needed, to guard against a race condition in which the
        // ClassFileProcessor thinks no transformation is needed, but the buffer is changed by
        // another thread at just the right time. https://github.com/cojen/Boxtin/issues/17
        classBuffer = classBuffer.clone();

        String name = lookup.lookupClass().getName();

        byte[] bytes = transform(lookup.lookupClass().getModule(), name, classBuffer);
        return bytes == null ? classBuffer : bytes;
    }

    private static byte[] transformHiddenClass3(MethodHandles.Lookup lookup, byte[] classBuffer) {
        SecurityAgent agent = agent();
        return agent == null ? classBuffer : agent.transformHiddenClass2(lookup, classBuffer);
    }
}
