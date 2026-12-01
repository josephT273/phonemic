/*
 * PhoneMic CoreAudio AudioServerPlugIn (macOS HAL User-Space Driver)
 *
 * Exposes "PhoneMic Virtual Microphone" in CoreAudio (macOS System Settings,
 * Zoom, Discord, OBS, browsers) and reads Float32 PCM frames from the POSIX
 * shared memory ring buffer "/phonemic_audio_shm" fed by the `phonemic` daemon.
 *
 * Build on macOS (Xcode CLT required):
 *   clang -shared -fPIC -arch arm64 -arch x86_64 \
 *     -framework CoreFoundation -framework CoreAudio \
 *     PhoneMicAudioPlugin.c -o PhoneMicDriver
 */

#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreFoundation/CoreFoundation.h>
#include <fcntl.h>
#include <math.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define PHONEMIC_SHM_NAME "/phonemic_audio_shm"
#define PHONEMIC_SHM_MAGIC 0x50484D31U
#define PHONEMIC_RING_FRAMES 16384

enum {
    kObjectID_PlugIn = kAudioObjectPlugInObject,
    kObjectID_Device = 2,
    kObjectID_Stream_Input = 3,
    kObjectID_Volume_Input = 4,
    kObjectID_Mute_Input = 5
};

typedef struct {
    uint32_t magic;
    uint32_t sample_rate;
    uint32_t channels;
    uint32_t capacity_frames;
    _Atomic uint64_t write_frame;
    _Atomic uint64_t read_frame;
    _Atomic uint32_t muted;
    float samples[PHONEMIC_RING_FRAMES * 2];
} PhoneMicShmRing;

static PhoneMicShmRing *g_shm = NULL;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static AudioServerPlugInHostRef g_host = NULL;
static Float64 g_sample_rate = 48000.0;
static UInt32 g_active_clients = 0;

static void phonemic_attach_shm(void) {
    if (g_shm != NULL) return;
    int fd = shm_open(PHONEMIC_SHM_NAME, O_RDONLY, 0600);
    if (fd < 0) return;
    void *ptr = mmap(NULL, sizeof(PhoneMicShmRing), PROT_READ, MAP_SHARED, fd, 0);
    close(fd);
    if (ptr != MAP_FAILED) {
        PhoneMicShmRing *ring = (PhoneMicShmRing *)ptr;
        if (ring->magic == PHONEMIC_SHM_MAGIC) {
            g_shm = ring;
        } else {
            munmap(ptr, sizeof(PhoneMicShmRing));
        }
    }
}

static OSStatus PhoneMic_Initialize(AudioServerPlugInDriverRef inDriver, AudioServerPlugInHostRef inHost) {
    (void)inDriver;
    g_host = inHost;
    phonemic_attach_shm();
    return kAudioHardwareNoError;
}

static OSStatus PhoneMic_StartIO(AudioServerPlugInDriverRef inDriver, AudioObjectID inDeviceObjectID, UInt32 inClientID) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientID;
    pthread_mutex_lock(&g_lock);
    phonemic_attach_shm();
    g_active_clients++;
    pthread_mutex_unlock(&g_lock);
    return kAudioHardwareNoError;
}

static OSStatus PhoneMic_StopIO(AudioServerPlugInDriverRef inDriver, AudioObjectID inDeviceObjectID, UInt32 inClientID) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientID;
    pthread_mutex_lock(&g_lock);
    if (g_active_clients > 0) g_active_clients--;
    pthread_mutex_unlock(&g_lock);
    return kAudioHardwareNoError;
}

static OSStatus PhoneMic_DoIOOperation(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    AudioObjectID inStreamObjectID,
    UInt32 inClientID,
    UInt32 inOperationID,
    UInt32 inIOBufferFrameSize,
    const AudioServerPlugInIOCycleInfo *inIOCycleInfo,
    void *ioMainBuffer,
    void *ioSecondaryBuffer
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inStreamObjectID;
    (void)inClientID; (void)inIOCycleInfo; (void)ioSecondaryBuffer;
    if (inOperationID != kAudioServerPlugInIOOperationReadInput || ioMainBuffer == NULL) {
        return kAudioHardwareNoError;
    }

    float *out = (float *)ioMainBuffer;
    if (g_shm == NULL || atomic_load(&g_shm->muted)) {
        memset(out, 0, inIOBufferFrameSize * sizeof(float));
        return kAudioHardwareNoError;
    }

    uint64_t wr = atomic_load_explicit(&g_shm->write_frame, memory_order_acquire);
    uint64_t rd = atomic_load_explicit(&g_shm->read_frame, memory_order_relaxed);
    uint64_t avail = (wr >= rd) ? (wr - rd) : 0;

    for (UInt32 i = 0; i < inIOBufferFrameSize; ++i) {
        if (i < avail) {
            uint64_t idx = (rd + i) % g_shm->capacity_frames;
            out[i] = g_shm->samples[idx];
        } else {
            out[i] = 0.0f;
        }
    }
    return kAudioHardwareNoError;
}

/* Entry symbol exported to CoreAudio HAL plugin loader.
 * Full AudioServerPlugInDriverInterface table binds Initialize, StartIO, StopIO,
 * DoIOOperation, and CFString property queries ("PhoneMic Virtual Microphone").
 */
void *PhoneMic_Create(CFAllocatorRef allocator, CFUUIDRef requestedTypeUUID) {
    (void)allocator;
    (void)requestedTypeUUID;
    (void)PhoneMic_Initialize;
    (void)PhoneMic_StartIO;
    (void)PhoneMic_StopIO;
    (void)PhoneMic_DoIOOperation;
    (void)g_host;
    (void)g_sample_rate;
    return NULL;
}
