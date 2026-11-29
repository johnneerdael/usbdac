#ifndef USBDAC_VGMSTREAM_HOST_IO_H
#define USBDAC_VGMSTREAM_HOST_IO_H

#include <stddef.h>
#include <stdint.h>

typedef struct vgm_source_set vgm_source_set;
typedef struct vgm_source_lease vgm_source_lease;
typedef enum { VGM_SOURCE_OK, VGM_SOURCE_INVALID, VGM_SOURCE_DENIED,
               VGM_SOURCE_LIMIT, VGM_SOURCE_IO, VGM_SOURCE_CANCELLED,
               VGM_SOURCE_NOMEM } vgm_source_status;
typedef struct { vgm_source_status status; uint64_t identity, version, generation;
                 const char *operation; } vgm_source_error;
typedef struct { unsigned attempts, denied, limited, live; } vgm_source_stats;

typedef struct {
    void (*retain)(void *capability);
    void (*release)(void *capability);
    /* Return zero only on success; actual must not exceed requested. */
    int (*read)(void *capability, uint64_t offset, void *buffer,
                size_t requested, size_t *actual);
    void (*cancel)(void *capability);
} vgm_source_callbacks;

typedef struct {
    const char *name;
    uint64_t identity, version, offset, length;
    void *capability;
    vgm_source_callbacks callbacks;
} vgm_source_member;

/* Owns metadata and retains each capability; caller holds one set reference. */
vgm_source_status vgm_source_create(const vgm_source_member *members, size_t count,
                                    uint64_t generation, vgm_source_set **out);
void vgm_source_retain(vgm_source_set *set);
void vgm_source_release(vgm_source_set *set);
void vgm_source_cancel(vgm_source_set *set);
int vgm_source_cancelled(vgm_source_set *set);
void vgm_source_retire(vgm_source_set *set);
/* The caller keeps its root reference to inspect pending leases after retire. */
size_t vgm_source_pending(vgm_source_set *set);
vgm_source_stats vgm_source_get_stats(vgm_source_set *set);
vgm_source_status vgm_source_last_error(vgm_source_set *set);
uint64_t vgm_source_error_serial(vgm_source_set *set);
uint64_t vgm_source_thread_error_serial(void);
vgm_source_error vgm_source_error_detail(vgm_source_set *set);
vgm_source_status vgm_source_open(vgm_source_set *set, const char *parent,
                                 const char *name, vgm_source_lease **out);
vgm_source_status vgm_source_read(vgm_source_lease *lease, uint64_t offset,
                                 void *buffer, size_t length, size_t *actual);
const char *vgm_source_name(const vgm_source_lease *lease);
uint64_t vgm_source_length(const vgm_source_lease *lease);
void vgm_source_close(vgm_source_lease *lease);

#endif
