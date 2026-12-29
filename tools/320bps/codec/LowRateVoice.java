package com.aether.core.media.voice;

public final class LowRateVoice {
    private native byte[] pack(int mode, short[] pcm);
    private native short[] unpack(int mode, int samples, byte[] frames);
    public static void main(String[] args) {
        System.loadLibrary("aether_note");
        LowRateVoice codec = new LowRateVoice();
        for (int mode : new int[] {4, 8}) {
            for (int n : new int[] {1, 319, 320, 321, 80000, 480000}) {
                short[] input = new short[n];
                for (int i=0; i<n; i++) input[i] = (short)(5000 * Math.sin(i * 0.2));
                byte[] frames = codec.pack(mode, input);
                if (frames.length != (n+319)/320*(mode==4?7:4) ||
                    codec.unpack(mode,n,frames).length != n ||
                    codec.unpack(mode,n,new byte[frames.length-1]) != null) throw new AssertionError();
            }
        }
        if (codec.pack(99,new short[320]) != null || codec.pack(4,new short[480001]) != null ||
            codec.unpack(8,-1,new byte[1]) != null) throw new AssertionError();
        System.out.println("JNI round trips and bounds passed");
    }
}
