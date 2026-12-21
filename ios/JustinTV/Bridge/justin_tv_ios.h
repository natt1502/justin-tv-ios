#ifndef JUSTIN_TV_IOS_H
#define JUSTIN_TV_IOS_H

#include <stdbool.h>

char *jt_init(const char *data_dir, bool is_low_gpu);
char *jt_call(const char *request_json);
void jt_free_string(char *ptr);

#endif
