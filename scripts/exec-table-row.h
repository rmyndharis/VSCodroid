// What the exec interceptor asks of exec-table-row.c. Included by that file
// and, through scripts/termux-exec.patch, by termux-exec's ExecIntercept.c.
#ifndef VSCODROID_EXEC_TABLE_ROW_H
#define VSCODROID_EXEC_TABLE_ROW_H

#include <stddef.h>

// As many as the trampoline takes (MAX_ROW_ARGS in exec-trampoline.c and in
// ToolchainManager). A longer row is not cut: it gives no options at all.
#define VSCODROID_EXEC_TABLE_ROW_MAX_OPTIONS 8

// The options the exec table carries for the file at `executable`. Returns how
// many were written to `options`, which has room for
// VSCODROID_EXEC_TABLE_ROW_MAX_OPTIONS, and 0 when no row is about this file.
// The strings live in `*storage`, which the caller frees once the exec has
// failed; it is NULL when the answer is 0.
__attribute__((visibility("hidden")))
size_t vscodroid_exec_table_row_options(const char *executable, const char **options, char **storage);

#endif
