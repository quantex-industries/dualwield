#pragma once
#include <cstdlib>
#define ASSERT(x) do { if (!(x)) abort(); } while (0)
#define ASSERT_MSG(x, ...) ASSERT(x)
