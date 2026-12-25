import type http from 'http';
import { Server, type Socket } from 'socket.io';
import type { Auth } from './auth';

/** How often an open connection's sign-in is checked again. */
export const SOCKET_RECHECK_MS = 60_000;

/**
 * Live dashboard updates. Only a signed-in admin may connect: the stream carries fleet positions. The sign-in is checked
 * again while the connection is open, so an expired token or a deleted account stops receiving, as it does on the REST API.
 */
export function attachSocket(server: http.Server, auth: Auth, corsOrigins: string[], recheckMs = SOCKET_RECHECK_MS): Server {
  const io = new Server(server, { cors: { origin: corsOrigins.length ? corsOrigins : false } });

  const signedIn = async (socket: Socket) => {
    const token = (socket.handshake.auth as { token?: unknown } | undefined)?.token;
    const info = await auth.authenticate(typeof token === 'string' ? token : undefined);
    return info?.role === 'admin';
  };

  io.use(async (socket, next) => {
    if (await signedIn(socket).catch(() => false)) return next();
    next(new Error('unauthorized'));
  });

  io.on('connection', (socket) => {
    const timer = setInterval(async () => {
      // A database fault is not an answer about the account: keep the connection and ask again next time.
      const ok = await signedIn(socket).catch(() => true);
      if (!ok) socket.disconnect(true);
    }, recheckMs);
    timer.unref();
    socket.on('disconnect', () => clearInterval(timer));
  });

  return io;
}
