#include <aaudio/AAudio.h>
#include <jni.h>
#include <stdlib.h>

#define TRANSITION_NS 100000000LL
#define WRITE_NS 20000000LL

enum Format {U8, S16LE, S16BE, FLOATLE, FLOATBE};

typedef struct {
    AAudioStream *stream;
    int32_t format, channels, rate, capacity, burst;
    int64_t short_writes, zero_writes;
    void *converted;
    size_t converted_bytes;
} Output;

static aaudio_format_t toAAudioFormat(int format) {
    return (format == FLOATLE || format == FLOATBE) ? AAUDIO_FORMAT_PCM_FLOAT : AAUDIO_FORMAT_PCM_I16;
}

JNIEXPORT jlong JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_create(JNIEnv *env, jobject obj, jint format,
                                                    jbyte channelCount, jint sampleRate, jint bufferSize) {
    (void)env; (void)obj;
    AAudioStreamBuilder *builder = NULL;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return 0;
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setFormat(builder, toAAudioFormat(format));
    AAudioStreamBuilder_setChannelCount(builder, channelCount);
    AAudioStreamBuilder_setSampleRate(builder, sampleRate);
    AAudioStream *stream = NULL;
    aaudio_result_t result = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (result != AAUDIO_OK || !stream) return 0;

    Output *out = calloc(1, sizeof(*out));
    if (!out || AAudioStream_getChannelCount(stream) != channelCount ||
            AAudioStream_getFormat(stream) != toAAudioFormat(format)) {
        AAudioStream_close(stream);
        free(out);
        return 0;
    }
    AAudioStream_setBufferSizeInFrames(stream, bufferSize);
    out->stream = stream;
    out->format = format;
    out->channels = channelCount;
    out->rate = AAudioStream_getSampleRate(stream);
    out->capacity = AAudioStream_getBufferCapacityInFrames(stream);
    out->burst = AAudioStream_getFramesPerBurst(stream);
    return (jlong)out;
}

// ByteBuffer.order() alone does not change the memory passed to AAudio. U8 must be expanded
// before writing PCM_I16 or the output stream would read past the end of the client's slice.
static const void *convert(Output *out, const uint8_t *input, size_t samples) {
    if (out->format == S16LE || out->format == FLOATLE) return input;
    size_t bytes = samples * (out->format == FLOATBE ? 4 : 2);
    if (out->converted_bytes < bytes) {
        void *next = realloc(out->converted, bytes);
        if (!next) return NULL;
        out->converted = next;
        out->converted_bytes = bytes;
    }
    if (out->format == U8) {
        int16_t *dst = out->converted;
        for (size_t i = 0; i < samples; i++) dst[i] = (int16_t)(((int)input[i] - 128) * 256);
    } else {
        uint8_t *dst = out->converted;
        size_t mask = out->format == FLOATBE ? 3 : 1;
        for (size_t i = 0; i < bytes; i++) dst[i] = input[i ^ mask];
    }
    return out->converted;
}

JNIEXPORT jint JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_write(JNIEnv *env, jobject obj, jlong streamPtr,
                                                   jobject buffer, jint numFrames) {
    (void)obj;
    Output *out = (Output *)streamPtr;
    if (!out || !buffer || numFrames <= 0) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    const uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    size_t samples = (size_t)numFrames * out->channels;
    size_t width = out->format == U8 ? 1 : (out->format >= FLOATLE ? 4 : 2);
    if (!data || capacity < 0 || samples * width > (size_t)capacity) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    const void *pcm = convert(out, data, samples);
    if (!pcm) return AAUDIO_ERROR_NO_MEMORY;
    int32_t written = AAudioStream_write(out->stream, pcm, numFrames, WRITE_NS);
    if (written == 0) out->zero_writes++;
    else if (written > 0 && written < numFrames) out->short_writes++;
    return written;
}

static void waitTransition(AAudioStream *stream, aaudio_stream_state_t state) {
    aaudio_stream_state_t next;
    AAudioStream_waitForStateChange(stream, state, &next, TRANSITION_NS);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_start(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (out && AAudioStream_requestStart(out->stream) == AAUDIO_OK)
        waitTransition(out->stream, AAUDIO_STREAM_STATE_STARTING);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_stop(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (out && AAudioStream_requestStop(out->stream) == AAUDIO_OK)
        waitTransition(out->stream, AAUDIO_STREAM_STATE_STOPPING);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_pause(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (out && AAudioStream_requestPause(out->stream) == AAUDIO_OK)
        waitTransition(out->stream, AAUDIO_STREAM_STATE_PAUSING);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_flush(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (out && AAudioStream_requestFlush(out->stream) == AAUDIO_OK)
        waitTransition(out->stream, AAUDIO_STREAM_STATE_FLUSHING);
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_drainStream(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (!out || out->rate <= 0) return JNI_FALSE;
    AAudioStream *stream = out->stream;
    aaudio_stream_state_t state = AAudioStream_getState(stream);
    if (state == AAUDIO_STREAM_STATE_STOPPED) return JNI_TRUE;
    if (state != AAUDIO_STREAM_STATE_STOPPING && AAudioStream_requestStop(stream) != AAUDIO_OK)
        return JNI_FALSE;
    int64_t timeout = TRANSITION_NS + 1000000000LL * out->capacity / out->rate;
    if (timeout > 2000000000LL) timeout = 2000000000LL;
    return AAudioStream_waitForStateChange(stream, AAUDIO_STREAM_STATE_STOPPING, &state, timeout) == AAUDIO_OK
        && state == AAUDIO_STREAM_STATE_STOPPED;
}

JNIEXPORT jlongArray JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_metrics(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)obj;
    Output *out = (Output *)streamPtr;
    if (!out) return NULL;
    int32_t xruns = AAudioStream_getXRunCount(out->stream);
    jlong values[] = {out->rate, out->capacity, out->burst, out->short_writes,
                      out->zero_writes, xruns > 0 ? xruns : 0};
    jlongArray result = (*env)->NewLongArray(env, 6);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 6, values);
    return result;
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_alsaserver_ALSAClient_close(JNIEnv *env, jobject obj, jlong streamPtr) {
    (void)env; (void)obj;
    Output *out = (Output *)streamPtr;
    if (!out) return;
    AAudioStream_close(out->stream);
    free(out->converted);
    free(out);
}
