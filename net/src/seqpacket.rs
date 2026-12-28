//! The game side of a session as a file descriptor: one end of an AF_UNIX SOCK_SEQPACKET pair.
use crate::node::{GamePort, Node};
use std::{
    io,
    os::fd::{AsRawFd, FromRawFd, IntoRawFd, OwnedFd, RawFd},
    sync::Arc,
};
use tokio::io::{unix::AsyncFd, Interest};

fn pair() -> io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [0; 2];
    // SAFETY: plain syscalls on descriptors that we own
    unsafe {
        if libc::socketpair(libc::AF_UNIX, libc::SOCK_SEQPACKET | libc::SOCK_CLOEXEC, 0, fds.as_mut_ptr()) != 0 {
            return Err(io::Error::last_os_error());
        }
        let r = (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1]));
        let size: libc::c_int = 1 << 20; // the kernel lowers this to what it allows
        for fd in fds {
            libc::setsockopt(fd, libc::SOL_SOCKET, libc::SO_SNDBUF, &size as *const _ as *const _, 4);
        }
        // only our end; the game decides for its own
        if libc::fcntl(fds[0], libc::F_SETFL, libc::O_NONBLOCK) != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(r)
    }
}

/// Opens the game channel and gives the descriptor for the game process; the caller owns it.
pub fn open(node: &Arc<Node>, ch: u8) -> Option<RawFd> {
    let h = node.handle()?;
    let _rt = h.enter();
    let (ours, theirs) = pair().ok()?;
    // SAFETY: the OwnedFd inside stays open and the same until the AsyncFd is dropped
    let fd = Arc::new(unsafe { AsyncFd::register(ours) }.ok()?);
    let GamePort { tx, mut rx } = node.attach(ch)?;
    let out = fd.clone();
    let writer = tokio::spawn(async move {
        while let Some(m) = rx.recv().await {
            let r = out
                .async_io(Interest::WRITABLE, |f| {
                    // SAFETY: the buffer lives for the whole call
                    let n = unsafe { libc::send(f.as_raw_fd(), m.as_ptr().cast(), m.len(), libc::MSG_NOSIGNAL) };
                    if n < 0 { Err(io::Error::last_os_error()) } else { Ok(()) }
                })
                .await;
            if r.is_err() {
                break;
            }
        }
        // the session is over: the game reads what is left, then end of file
        // SAFETY: plain syscall
        unsafe { libc::shutdown(out.as_raw_fd(), libc::SHUT_RDWR) };
    });
    tokio::spawn(async move {
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let r = fd
                .async_io(Interest::READABLE, |f| {
                    // SAFETY: as above
                    let n = unsafe { libc::recv(f.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len(), libc::MSG_TRUNC) };
                    if n < 0 { Err(io::Error::last_os_error()) } else { Ok(n as usize) }
                })
                .await;
            match r {
                Ok(0) | Err(_) => break,
                Ok(n) if n > buf.len() => tx.too_big(),
                Ok(n) => {
                    if !tx.send(&buf[..n]).await {
                        break;
                    }
                }
            }
        }
        drop(tx); // detaches
        writer.abort();
    });
    Some(theirs.into_raw_fd())
}
