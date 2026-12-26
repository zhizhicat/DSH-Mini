#!/usr/bin/env python3
"""DSH-Mini: apply bionic compatibility patches to bash 5.3 source.
定点替换 + 断言（LR-033 教训：锚点必须唯一且替换必须可验证）。"""
import sys, pathlib

SRC = pathlib.Path(sys.argv[1])  # bash-5.3 source root
PREFIX = "/data/user/0/app.dsh.mini/files/dsh"
ok = []

def patch(path, old, new, must=1):
    p = SRC / path
    t = p.read_text()
    n = t.count(old)
    assert n == must, f"{path}: 锚点出现 {n} 次(期望 {must}): {old[:60]!r}"
    p.write_text(t.replace(old, new))
    ok.append(f"{path}: 1处")

# 1. bashline.c 组名补全：bionic 无 getgrent（grp.h 有但遍历函数缺）→ stub
patch("bashline.c",
      "#if defined (__WIN32__) || defined (__OPENNT) || !defined (HAVE_GRP_H)\n  return ((char *)NULL);\n#else\n  static char *gname = (char *)NULL;",
      "#if defined (__WIN32__) || defined (__OPENNT) || !defined (HAVE_GRP_H) || !defined (HAVE_GETGRENT)\n  return ((char *)NULL);\n#else\n  static char *gname = (char *)NULL;")

# 2. config-top.h 默认 PATH：安卓系统命令在 /system/bin
patch("config-top.h",
      '"/usr/local/bin:/usr/local/sbin:/usr/bin:/usr/sbin:/bin:/sbin:."',
      f'"{PREFIX}/bin:/system/bin:/system/xbin:."')
patch("config-top.h",
      '"/bin:/usr/bin:/sbin:/usr/sbin"',
      '"/system/bin:/system/xbin"')
patch("config-top.h",
      '/* #define SYS_BASHRC "/etc/bash.bashrc" */',
      f'#define SYS_BASHRC "{PREFIX}/etc/bash.bashrc"')

# 3. pathnames.h.in：hosts 在安卓 /system/etc，profile 移沙箱
patch("pathnames.h.in",
      '#define DEFAULT_HOSTS_FILE "/etc/hosts"',
      '#define DEFAULT_HOSTS_FILE "/system/etc/hosts"')
patch("pathnames.h.in",
      '#define SYS_PROFILE "/etc/profile"',
      f'#define SYS_PROFILE "{PREFIX}/etc/profile"')

# 4. shell.c /tmp 检测 → 沙箱 tmp（壳负责创建）
patch("shell.c",
      'stat ("/tmp", &sb)',
      f'stat ("{PREFIX}/tmp", &sb)')
patch("shell.c",
      'could not find /tmp',
      f'could not find {PREFIX}/tmp')

# 5. error.c trace 日志路径
patch("error.c",
      '"/tmp/bash-trace.log"',
      f'"{PREFIX}/tmp/bash-trace.log"')

# 6. bashline.c 4145 上游笔误（rl_point++: 冒号）——#else 分支语法错误，VI_MODE+非多字节组合必炸，无条件修
patch("bashline.c",
      "    rl_point++:\n",
      "    rl_point++;\n")

# 7. printf.def 358 裸赋值（声明在 HANDLE_MULTIBYTE 内、赋值无保护——上游第二处笔误），条件包裹
patch("builtins/printf.def",
      "  mb_cur_max = MB_CUR_MAX;\n",
      "#if defined (HANDLE_MULTIBYTE)\n  mb_cur_max = MB_CUR_MAX;\n#endif\n")

# 8. smatch.c 非 multibyte 路径缺 locale_utf8locale 声明（shmbutil.h 的声明在 HANDLE_MULTIBYTE 块内）
patch("lib/glob/smatch.c",
      '#include "shmbutil.h"',
      '#include "shmbutil.h"\nextern int locale_utf8locale;')

# 9. anonfile.c 调 memfd_create 但不 include <sys/mman.h>（glibc 环境侥幸可见，bionic 不行）
patch("lib/sh/anonfile.c",
      "#if defined (HAVE_MEMFD_CREATE) && !defined (MFD_NOEXEC_SEAL)\n#  define MFD_NOEXEC_SEAL 0\n#endif",
      "#if defined (HAVE_MEMFD_CREATE)\n#  include <sys/mman.h>\n#  if !defined (MFD_NOEXEC_SEAL)\n#    define MFD_NOEXEC_SEAL 0\n#  endif\n#endif")

print("PATCH OK:", len(ok), "项全部命中")
