/*
 * test_harness.h — a hand-rolled assert harness. No framework, no
 * dependencies beyond <stdio.h> and <string.h>.
 *
 * Usage: exactly one translation unit writes
 *
 *     #define TEST_HARNESS_DEFINE_GLOBALS
 *     #include "test_harness.h"
 *
 * before any other include of this header, defines its tests, and ends with
 *
 *     int main(void) { TEST_RUN(some_test); ... return TEST_REPORT(); }
 *
 * Checks never abort: a failing check is reported and the run continues, so
 * one broken function does not hide the rest of the suite. main() returns 0
 * only when nothing failed.
 */
#ifndef TEST_HARNESS_H
#define TEST_HARNESS_H

#include <stddef.h>
#include <stdio.h>
#include <string.h>

#ifdef TEST_HARNESS_DEFINE_GLOBALS
int g_test_checks = 0;
int g_test_failures = 0;
const char *g_test_current = "(none)";
#else
extern int g_test_checks;
extern int g_test_failures;
extern const char *g_test_current;
#endif

static inline int test_bool_(int condition, const char *expression,
                             const char *file, int line) {
  g_test_checks++;
  if (!condition) {
    g_test_failures++;
    fprintf(stderr, "FAIL %s:%d [%s]\n  expected true: %s\n", file, line,
            g_test_current, expression);
    return 0;
  }
  return 1;
}

static inline int test_int_eq_(long long actual, long long expected,
                               const char *expression, const char *file,
                               int line) {
  g_test_checks++;
  if (actual != expected) {
    g_test_failures++;
    fprintf(stderr, "FAIL %s:%d [%s]\n  %s == %lld, expected %lld\n", file,
            line, g_test_current, expression, actual, expected);
    return 0;
  }
  return 1;
}

static inline int test_str_eq_(const char *actual, const char *expected,
                               const char *expression, const char *file,
                               int line) {
  g_test_checks++;
  if (actual == NULL || expected == NULL || strcmp(actual, expected) != 0) {
    g_test_failures++;
    fprintf(stderr, "FAIL %s:%d [%s]\n  %s == \"%s\", expected \"%s\"\n", file,
            line, g_test_current, expression,
            (actual != NULL) ? actual : "(null)",
            (expected != NULL) ? expected : "(null)");
    return 0;
  }
  return 1;
}

static inline int test_mem_eq_(const void *actual, const void *expected,
                               size_t length, const char *expression,
                               const char *file, int line) {
  g_test_checks++;
  if (actual == NULL || expected == NULL ||
      memcmp(actual, expected, length) != 0) {
    g_test_failures++;
    fprintf(stderr, "FAIL %s:%d [%s]\n  %s differs from the expected %zu "
                    "bytes\n",
            file, line, g_test_current, expression, length);
    return 0;
  }
  return 1;
}

static inline int test_report_(void) {
  printf("\n%d check%s, %d failure%s\n", g_test_checks,
         (g_test_checks == 1) ? "" : "s", g_test_failures,
         (g_test_failures == 1) ? "" : "s");
  if (g_test_failures == 0) {
    printf("OK\n");
    return 0;
  }
  printf("FAILED\n");
  return 1;
}

#define TEST_TRUE(condition) \
  test_bool_((condition) ? 1 : 0, #condition, __FILE__, __LINE__)

#define TEST_FALSE(condition) \
  test_bool_((condition) ? 0 : 1, "!(" #condition ")", __FILE__, __LINE__)

#define TEST_EQ(actual, expected)                                     \
  test_int_eq_((long long)(actual), (long long)(expected), #actual, \
               __FILE__, __LINE__)

#define TEST_STR_EQ(actual, expected) \
  test_str_eq_((actual), (expected), #actual, __FILE__, __LINE__)

#define TEST_MEM_EQ(actual, expected, length) \
  test_mem_eq_((actual), (expected), (length), #actual, __FILE__, __LINE__)

#define TEST_RUN(fn)         \
  do {                       \
    g_test_current = #fn;    \
    printf("  %s\n", #fn);   \
    fn();                    \
    g_test_current = "(none)"; \
  } while (0)

#define TEST_REPORT() test_report_()

#endif /* TEST_HARNESS_H */
