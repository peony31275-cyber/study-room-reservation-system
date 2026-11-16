/**
 * The admin area, loaded only when an administrator opens it: students never download it. AppRoutes
 * imports this module lazily, so the bundler gives it a chunk of its own.
 */
export { AdminLayout } from '../../components/layout/AdminLayout';
export { AdminOverviewPage } from './AdminOverviewPage';
export { AdminReservationsPage } from './AdminReservationsPage';
export { AdminRoomCreatePage } from './AdminRoomCreatePage';
export { AdminRoomEditPage } from './AdminRoomEditPage';
export { AdminNotFoundPage } from './AdminRoomNotFound';
export { AdminRoomPage } from './AdminRoomPage';
export { AdminRoomsPage } from './AdminRoomsPage';
