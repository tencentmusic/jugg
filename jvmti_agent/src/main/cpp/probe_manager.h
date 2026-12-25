#ifndef JUGG_PROBE_MANAGER_H
#define JUGG_PROBE_MANAGER_H

#include <jni.h>
#include "jvmti.h"

/**
 * Initializes the dedicated JVMTI breakpoint probe environment once per process.
 * Keeps `jvmti` alive on first successful initialization; disposes it on failure or duplicate attach.
 */
jint HandleProbeInit(jvmtiEnv* jvmti, JNIEnv* jni);

#endif  // JUGG_PROBE_MANAGER_H
