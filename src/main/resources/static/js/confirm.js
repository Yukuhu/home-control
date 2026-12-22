// A form with data-confirm deletes something, so it puts that question first, in a dialog whose button says what the
// form's own button says. Without this script the form is sent at once.
const dialog = document.getElementById("confirm-dialog");
let form;
let confirmed; // the form while it is sent again after a "yes"

// Asked before the event reaches the form, so that nothing on the page takes a form for sent that is only asking.
document.addEventListener("submit", (event) => {
    const question = event.target.dataset.confirm;
    if (!question || event.target === confirmed) {
        return;
    }
    event.preventDefault();
    event.stopPropagation();
    form = event.target;
    document.getElementById("confirm-question").textContent = question;
    document.getElementById("confirm-action").textContent = form.querySelector("button[type='submit']").textContent;
    dialog.returnValue = ""; // Escape may leave the value alone, and it may still be the last question's answer
    dialog.showModal();
}, { capture: true });

dialog.addEventListener("close", () => {
    if (dialog.returnValue === "confirm") {
        confirmed = form;
        form.requestSubmit();
        confirmed = null;
    }
});
