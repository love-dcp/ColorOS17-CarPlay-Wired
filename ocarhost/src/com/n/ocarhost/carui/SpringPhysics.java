package com.n.ocarhost.carui;

/** Semi-implicit Euler spring physics used by the self-drawn CarPlay UI. */
public final class SpringPhysics {
    public static final float PAGE_STIFF = 320f;
    public static final float PAGE_DAMP = 33f;
    public static final float PRESS_STIFF = 520f;
    public static final float PRESS_DAMP = 34f;
    public static final float ZOOM_STIFF = 340f;
    public static final float ZOOM_DAMP = 34f;

    private SpringPhysics() {
    }

    public static final class Spring1D {
        public float value;
        public float velocity;
        public float target;
        public float stiffness;
        public float damping;

        public Spring1D() {
            this(0f, PAGE_STIFF, PAGE_DAMP);
        }

        public Spring1D(float value, float stiffness, float damping) {
            this.value = value;
            this.target = value;
            this.velocity = 0f;
            this.stiffness = stiffness;
            this.damping = damping;
        }

        public void set(float value, float target, float stiffness, float damping) {
            this.value = value;
            this.target = target;
            this.velocity = 0f;
            this.stiffness = stiffness;
            this.damping = damping;
        }

        public void snap(float value) {
            this.value = value;
            this.target = value;
            this.velocity = 0f;
        }

        public boolean isSettled() {
            return Math.abs(value - target) < 0.0005f
                    && Math.abs(velocity) < 0.005f;
        }

        /** Returns true while the spring is still active. */
        public boolean step(float dt) {
            if (dt < 0.001f) dt = 0.001f;
            if (dt > 0.033f) dt = 0.033f;

            float acc = -stiffness * (value - target) - damping * velocity;
            velocity += acc * dt;
            value += velocity * dt;

            if (Math.abs(value - target) < 0.0005f
                    && Math.abs(velocity) < 0.005f) {
                value = target;
                velocity = 0f;
                return false;
            }
            return true;
        }
    }

    /** iOS-style rubber-band resistance for an offset against a dimension. */
    public static float rubberBand(float offset, float dim) {
        if (dim <= 0f) return 0f;
        float c = 0.55f;
        float a = Math.abs(offset);
        return (float) (Math.signum(offset) * (a * dim * c) / (dim + a * c));
    }
}
