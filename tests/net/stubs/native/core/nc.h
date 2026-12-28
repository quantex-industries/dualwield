#pragma once
#include <stdio.h>
#define nc_log(tag, ...) (getenv("VERBOSE") ? (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr)) : 0)
