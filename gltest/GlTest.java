import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.AL10;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL20.*;

/** Self-test of the port's window, input, OpenGL and audio layers. Not part of the game. */
public class GlTest {
    public static void main(String[] args) {
        if (!glfwInit()) throw new IllegalStateException("glfwInit failed");
        long window = glfwCreateWindow(1280, 720, "Port self-test", 0, 0);
        if (window == 0) throw new IllegalStateException("glfwCreateWindow failed");
        glfwMakeContextCurrent(window);
        GL.createCapabilities();
        System.out.println("TEST renderer: " + glGetString(GL_RENDERER));
        System.out.println("TEST version: " + glGetString(GL_VERSION));

        int shader = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(shader, "#version 120\nvoid main() { gl_FragColor = vec4(1.0, 0.8, 0.2, 1.0); }");
        glCompileShader(shader);
        int program = glCreateProgram();
        glAttachShader(program, shader);
        glLinkProgram(program);
        System.out.println("TEST shader linked: " + (glGetProgrami(program, GL_LINK_STATUS) == GL_TRUE));

        playBeep();

        glfwSetKeyCallback(window, (w, key, scancode, action, mods) ->
                System.out.println("TEST key " + key + " action " + action + " mods " + mods));
        glfwSetMouseButtonCallback(window, (w, button, action, mods) -> {
            double[] x = new double[1], y = new double[1];
            glfwGetCursorPos(w, x, y);
            System.out.println("TEST mouse " + button + " action " + action + " at " + (int) x[0] + "," + (int) y[0]);
        });
        glfwSetCharCallback(window, (w, c) -> System.out.println("TEST char " + c));
        glfwSetScrollCallback(window, (w, x, y) -> System.out.println("TEST scroll " + y));
        glfwSetWindowFocusCallback(window, (w, f) -> System.out.println("TEST focus " + f));
        glfwSwapInterval(1);

        int frames = 0;
        double since = glfwGetTime();
        while (!glfwWindowShouldClose(window)) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                int[] width = new int[1], height = new int[1];
                glfwGetFramebufferSize(window, width, height);
                glViewport(0, 0, width[0], height[0]);
                glClearColor(0.1f, 0.25f, 0.15f, 1f);
                glClear(GL_COLOR_BUFFER_BIT);
                glMatrixMode(GL_PROJECTION);
                glLoadIdentity();
                glOrtho(0, width[0], height[0], 0, -1, 1);
                glMatrixMode(GL_MODELVIEW);
                glLoadIdentity();

                // Spinning fixed-function triangle.
                glPushMatrix();
                glTranslatef(width[0] / 2f, height[0] / 2f, 0);
                glRotatef((float) (glfwGetTime() * 60), 0, 0, 1);
                glBegin(GL_TRIANGLES);
                glColor3f(1, 0, 0); glVertex2f(0, -200);
                glColor3f(0, 1, 0); glVertex2f(173, 100);
                glColor3f(0, 0, 1); glVertex2f(-173, 100);
                glEnd();
                glPopMatrix();

                // Shader square following the cursor.
                double[] x = new double[1], y = new double[1];
                glfwGetCursorPos(window, x, y);
                float size = glfwGetMouseButton(window, GLFW_MOUSE_BUTTON_LEFT) == GLFW_PRESS ? 60 : 24;
                glUseProgram(program);
                glBegin(GL_QUADS);
                glVertex2f((float) x[0] - size, (float) y[0] - size);
                glVertex2f((float) x[0] + size, (float) y[0] - size);
                glVertex2f((float) x[0] + size, (float) y[0] + size);
                glVertex2f((float) x[0] - size, (float) y[0] + size);
                glEnd();
                glUseProgram(0);

                // Corner markers: white top-left, red top-right, blue bottom-left.
                float[][] corners = {{0, 0, 1, 1, 1}, {width[0] - 40, 0, 1, 0, 0}, {0, height[0] - 40, 0, 0, 1}};
                for (float[] c : corners) {
                    glColor3f(c[2], c[3], c[4]);
                    glRectf(c[0], c[1], c[0] + 40, c[1] + 40);
                }

                if (frames == 30) {
                    System.out.println("TEST framebuffer: " + width[0] + "x" + height[0]);
                    ByteBuffer pixel = stack.malloc(4);
                    glReadPixels(10, 10, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
                    System.out.println("TEST background pixel: " + (pixel.get(0) & 255) + ","
                            + (pixel.get(1) & 255) + "," + (pixel.get(2) & 255) + " error " + glGetError());
                }
            }
            glfwSwapBuffers(window);
            glfwPollEvents();
            frames++;
            if (glfwGetTime() - since >= 5) {
                System.out.println("TEST fps: " + Math.round(frames / (glfwGetTime() - since)));
                frames = 0;
                since = glfwGetTime();
            }
        }
        glfwTerminate();
    }

    private static void playBeep() {
        long device = ALC10.alcOpenDevice((ByteBuffer) null);
        if (device == 0) {
            System.out.println("TEST audio: no device");
            return;
        }
        long context = ALC10.alcCreateContext(device, (int[]) null);
        ALC10.alcMakeContextCurrent(context);
        AL.createCapabilities(ALC.createCapabilities(device));
        int buffer = AL10.alGenBuffers(), source = AL10.alGenSources();
        ShortBuffer samples = org.lwjgl.BufferUtils.createShortBuffer(11025);
        for (int i = 0; i < samples.capacity(); i++)
            samples.put(i, (short) (Math.sin(i * 2 * Math.PI * 660 / 44100) * 6000));
        AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, samples, 44100);
        AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
        AL10.alSourcePlay(source);
        System.out.println("TEST audio: " + ALC10.alcGetString(device, ALC10.ALC_DEVICE_SPECIFIER)
                + " error " + AL10.alGetError());
    }
}
