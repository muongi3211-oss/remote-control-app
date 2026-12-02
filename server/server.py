import ctypes
import socket
import struct
import threading
import time
import cv2
import mss
import numpy as np
import pyautogui

try:
    ctypes.windll.user32.SetProcessDPIAware()
except Exception:
    pass

HOST = '0.0.0.0'
PORT = 5555
TARGET_FPS = 45
MAX_WIDTH = 1280       # Giảm xuống 960 hoặc 1024 nếu muốn siêu mượt qua Wi-Fi yếu
JPEG_QUALITY = 58      # Mức cân bằng tốt giữa độ nét và tốc độ

pyautogui.FAILSAFE = False
pyautogui.PAUSE = 0


def norm_to_screen(nx_str, ny_str, monitor):
    nx = max(0.0, min(1.0, float(nx_str)))
    ny = max(0.0, min(1.0, float(ny_str)))
    x = int(monitor['left'] + nx * (monitor['width'] - 1))
    y = int(monitor['top'] + ny * (monitor['height'] - 1))
    return x, y


def handle_commands(conn, monitor):
    try:
        f = conn.makefile('r', encoding='utf-8', newline='\n')
        for line in f:
            cmd = line.strip()
            if not cmd:
                continue
            parts = cmd.split(':', 2)
            action = parts[0]

            if action == 'MOVE_AT' and len(parts) >= 3:
                x, y = norm_to_screen(parts[1], parts[2], monitor)
                pyautogui.moveTo(x, y, duration=0)
            elif action == 'CLICK_AT' and len(parts) >= 3:
                x, y = norm_to_screen(parts[1], parts[2], monitor)
                pyautogui.click(x=x, y=y)
            elif action == 'RCLICK_AT' and len(parts) >= 3:
                x, y = norm_to_screen(parts[1], parts[2], monitor)
                pyautogui.rightClick(x=x, y=y)
            elif action == 'MOUSE_DOWN' and len(parts) >= 3:
                x, y = norm_to_screen(parts[1], parts[2], monitor)
                pyautogui.mouseDown(x=x, y=y)
            elif action == 'MOUSE_UP' and len(parts) >= 3:
                x, y = norm_to_screen(parts[1], parts[2], monitor)
                pyautogui.mouseUp(x=x, y=y)
            elif action == 'RCLICK':
                pyautogui.rightClick()
            elif action == 'SCROLL' and len(parts) >= 2:
                amount = int(parts[1])
                pyautogui.scroll(amount * 60)
            elif action == 'TEXT' and len(parts) >= 2:
                pyautogui.write(parts[1], interval=0.01)
            elif action == 'KEY' and len(parts) >= 2:
                pyautogui.press(parts[1])
    except Exception:
        pass


def draw_cursor_scaled(frame_bgr, monitor, scale):
    x, y = pyautogui.position()
    rel_x = int((x - monitor['left']) * scale)
    rel_y = int((y - monitor['top']) * scale)
    h, w, _ = frame_bgr.shape

    if 0 <= rel_x < w and 0 <= rel_y < h:
        pts = np.array([
            [rel_x, rel_y],
            [rel_x, rel_y + 20],
            [rel_x + 5, rel_y + 15],
            [rel_x + 10, rel_y + 23],
            [rel_x + 13, rel_y + 21],
            [rel_x + 8, rel_y + 13],
            [rel_x + 14, rel_y + 13]
        ], np.int32)
        cv2.fillPoly(frame_bgr, [pts], (255, 255, 255))
        cv2.polylines(frame_bgr, [pts], True, (0, 0, 0), 2)


def main():
    server_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server_socket.bind((HOST, PORT))
    server_socket.listen(1)
    print(f"PC Server đang lắng nghe tại {HOST}:{PORT}...")

    frame_interval = 1.0 / TARGET_FPS
    encode_params = [int(cv2.IMWRITE_JPEG_QUALITY), JPEG_QUALITY]

    while True:
        conn, addr = server_socket.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 65536)
        print(f"Đã kết nối từ: {addr}")

        try:
            with mss.mss() as sct:
                monitor = sct.monitors[1] if len(sct.monitors) > 1 else sct.monitors[0]
                cmd_thread = threading.Thread(
                    target=handle_commands, args=(conn, monitor), daemon=True
                )
                cmd_thread.start()

                orig_w = monitor['width']
                orig_h = monitor['height']
                scale = min(1.0, MAX_WIDTH / float(orig_w)) if orig_w > 0 else 1.0
                target_w = int(orig_w * scale)
                target_h = int(orig_h * scale)

                while True:
                    start_t = time.perf_counter()

                    img = sct.grab(monitor)
                    frame_bgr = np.asarray(img)[:, :, :3]

                    if scale < 1.0:
                        frame_bgr = cv2.resize(
                            frame_bgr, (target_w, target_h), interpolation=cv2.INTER_NEAREST
                        )
                    else:
                        frame_bgr = frame_bgr.copy()

                    draw_cursor_scaled(frame_bgr, monitor, scale)

                    success, encoded = cv2.imencode('.jpg', frame_bgr, encode_params)
                    if not success:
                        continue

                    data = encoded.tobytes()
                    header = struct.pack(">I", len(data))
                    conn.sendall(header + data)

                    elapsed = time.perf_counter() - start_t
                    if elapsed < frame_interval:
                        time.sleep(frame_interval - elapsed)

        except (ConnectionResetError, BrokenPipeError, OSError) as e:
            print(f"Ngắt kết nối ({e}). Đang chờ kết nối mới...")
        finally:
            try:
                conn.close()
            except OSError:
                pass


if __name__ == '__main__':
    main()
