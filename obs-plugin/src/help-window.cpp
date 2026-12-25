#include "help-window.hpp"

#include <obs-module.h>

#include <QApplication>
#include <QDialog>
#include <QDialogButtonBox>
#include <QFile>
#include <QPointer>
#include <QTextBrowser>
#include <QVBoxLayout>

namespace lensbridge {

void show_help_window()
{
	static QPointer<QDialog> window; // 창이 닫혀 지워지면 저절로 비워진다
	if (window) {
		window->raise();
		window->activateWindow();
		return;
	}

	QString html;
	// 언어별 파일 이름은 번역 파일이 정한다. 번역이 없는 언어는 영어(en-US)로 열린다.
	if (char *path = obs_module_file(obs_module_text("Help.File"))) {
		QFile file(QString::fromUtf8(path));
		if (file.open(QIODevice::ReadOnly))
			html = QString::fromUtf8(file.readAll());
		else
			blog(LOG_WARNING, "[LensBridge] 도움말 파일을 열 수 없음: %s", path);
		bfree(path);
	}
	if (html.isEmpty())
		html = QString::fromUtf8(obs_module_text("Help.Missing"));

	// 속성 창의 자식으로 만들어 속성 창 위에 뜨고, 속성 창을 닫으면 같이 닫힌다. 띄워 둔 채로 설정을 바꿀 수 있다.
	auto *dialog = new QDialog(QApplication::activeWindow());
	dialog->setAttribute(Qt::WA_DeleteOnClose);
	dialog->setWindowTitle(QString::fromUtf8(obs_module_text("Help.Title")));
	dialog->setWindowFlag(Qt::WindowContextHelpButtonHint, false);
	dialog->resize(560, 640);

	auto *text = new QTextBrowser(dialog);
	text->setOpenExternalLinks(true);
	text->document()->setDocumentMargin(14);
	text->setHtml(html);

	auto *buttons = new QDialogButtonBox(QDialogButtonBox::Close, dialog);
	QObject::connect(buttons, &QDialogButtonBox::rejected, dialog, &QDialog::close);

	auto *layout = new QVBoxLayout(dialog);
	layout->addWidget(text);
	layout->addWidget(buttons);

	window = dialog;
	dialog->show();
}

} // namespace lensbridge
