/* Android/bionic 替代实现：glibc libutil 的 openpty / forkpty。
   供 node-pty 1.2.0-beta.15 的 src/unix/pty.cc 使用（它 #include <pty.h>）。 */
#ifndef DSH_MINI_PTY_SHIM_H
#define DSH_MINI_PTY_SHIM_H
#include <fcntl.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

static inline int openpty(int *amaster, int *aslave, char *name,
                          const struct termios *termp, const struct winsize *winp) {
  int master = posix_openpt(O_RDWR | O_NOCTTY);
  if (master < 0) return -1;
  if (grantpt(master) != 0 || unlockpt(master) != 0) { close(master); return -1; }
  char buf[PATH_MAX];
  if (ptsname_r(master, buf, sizeof buf) != 0) { close(master); return -1; }
  int slave = open(buf, O_RDWR | O_NOCTTY);
  if (slave < 0) { close(master); return -1; }
  if (termp) tcsetattr(slave, TCSANOW, termp);
  if (winp) ioctl(master, TIOCSWINSZ, winp);
  if (name) strcpy(name, buf);
  *amaster = master; *aslave = slave;
  return 0;
}

static inline int login_tty(int fd) {
  setsid();
  ioctl(fd, TIOCSCTTY, 0);
  dup2(fd, 0); dup2(fd, 1); dup2(fd, 2);
  if (fd > 2) close(fd);
  return 0;
}

static inline pid_t forkpty(int *amaster, char *name,
                            const struct termios *termp, const struct winsize *winp) {
  int master, slave;
  if (openpty(&master, &slave, name, termp, winp) != 0) return -1;
  pid_t pid = fork();
  if (pid < 0) { close(master); close(slave); return -1; }
  if (pid == 0) { close(master); login_tty(slave); return 0; }
  close(slave);
  *amaster = master;
  return pid;
}
#endif
