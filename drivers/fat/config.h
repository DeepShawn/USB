#include "ffconf.h"

#undef FF_FS_READONLY
#define FF_FS_READONLY 1
#undef FF_CODE_PAGE
#define FF_CODE_PAGE 437
#undef FF_USE_LFN
#define FF_USE_LFN 2
#undef FF_LFN_UNICODE
#define FF_LFN_UNICODE 1
#undef FF_MAX_SS
#define FF_MAX_SS 4096
#undef FF_LBA64
#define FF_LBA64 1
#undef FF_FS_EXFAT
#define FF_FS_EXFAT 1
